package jp.pirijuggler.paper.game;

import com.google.gson.*;
import jp.pirijuggler.paper.machine.Machine;
import jp.pirijuggler.paper.game.GameTransition.Scheduled;
import jp.pirijuggler.common.protocol.*;
import jp.pirijuggler.common.reel.*;
import jp.pirijuggler.paper.machine.DomainException;
import jp.pirijuggler.paper.reel.*;
import jp.pirijuggler.paper.session.Session;
import jp.pirijuggler.paper.threading.MainThread;
import java.util.*;

/**
 * No-LCD machine (NO_LCD): aim-and-follow small roles, a 32-game omen shown
 * only through reel control, red-7 sets with a 5-game continuation judge and
 * blue-7 stock sets. Follows the SkillStopGame skeleton: immutable snapshot
 * planning, machine_state_json for machine-local state, BIG_* session states
 * for the AT so existing accounting and recovery contracts keep working.
 * Internal omen state (held bonus, announcement timing, a rare-triggered
 * entry held for the next game) stays in machine_state_json and is never
 * copied into the public state; the one deliberate exception is the PIRI
 * CHANCE lamp, lit while an omen runs with the bonus already held.
 * Statistics判定: each red-7 set counts as one REG (the announcement set
 * and every continuation-judge red set), and each blue-7 stock counts as
 * one BIG when it is acquired (the initial set on blue entry, whether from
 * the judge or a middle cherry, and every stock drawn during a blue set;
 * playing a stocked set does not recount it). bonus_type carries the
 * current/last判定 type through the AT and the following judge.
 */
public final class NoLcdGame implements GameEngine {
    private record Motion(UUID spin, double left, double center, double right, ReelMotion.Profile profile, long started) {
        double[] starts() { return new double[]{left, center, right}; }
    }

    private final RandomStreams random;
    private final NoLcdControl solver = new NoLcdControl();
    private final MainThread main;
    private final Map<UUID, Motion> motions = new HashMap<>();

    public NoLcdGame(RandomStreams random, MainThread main) {
        this.random = random;
        this.main = main;
    }

    @Override
    public GameTransition plan(Session before, Machine machine, PacketType action, long sequence, long now,
                               long receivedNanos, int ping, Integer pressed) {
        String forcedEntry = null;
        JsonObject runtime = machine.runtimeJson() == null ? new JsonObject()
                : JsonParser.parseString(machine.runtimeJson()).getAsJsonObject();
        if (runtime.has("forceNoLcdEntry")) forcedEntry = runtime.get("forceNoLcdEntry").getAsString();
        GameTransition t = plan(before, action, sequence, machine.setting(), now, receivedNanos, ping, pressed, forcedEntry);
        if (t.lever() && forcedEntry != null) {
            runtime.remove("forceNoLcdEntry");
            return new GameTransition(t.transaction(), t.before(), t.after(), t.bet(), t.payout(), t.normalSpins(),
                    t.finished(), t.lever(), t.bonusStarted(), t.bonusEnded(), t.publicDelayMs(), t.packets(),
                    t.afterStart(), t.scheduled(), runtime.toString());
        }
        return t;
    }

    public GameTransition plan(Session before, PacketType action, long sequence, int setting, long now,
                               long receivedNanos, int ping) {
        return plan(before, action, sequence, setting, now, receivedNanos, ping, null, null);
    }

    GameTransition plan(Session before, PacketType action, long sequence, int setting, long now,
                        long receivedNanos, int ping, Integer clientPressedIndex, String forcedEntry) {
        main.requireMainThread();
        if (before.lifecycle() != Session.Lifecycle.ACTIVE) throw new DomainException("SESSION_MISMATCH");
        if (sequence <= before.sequence()) throw new DomainException("SEQUENCE_OLD");
        var values = new LinkedHashMap<>(before.snapshot());
        values.put("last_client_sequence", sequence);
        values.put("last_activity", now);
        var packets = new ArrayList<Envelope>();
        var afterStart = new ArrayList<Envelope>();
        var scheduled = new ArrayList<Scheduled>();
        int bet = 0, payout = 0, spins = 0;
        boolean finished = false, lever = false, bonusEnded = false;
        String bonusStarted = null;
        long publicDelay = 0;
        Session.GameState state = before.state();
        JsonObject ms = stateJson(values);

        if (action == PacketType.SPACE_ACTION && state == Session.GameState.SEATED_READY) {
            var result = balance(before).bet(NoLcdOdds.BET);
            putBalance(values, result.balance());
            if (result.accepted()) {
                bet = NoLcdOdds.BET;
                values.put("game_state", "NORMAL_BETTED");
                values.put("current_bet", NoLcdOdds.BET);
                values.put("pay_display", 0);
                packets.add(accepted(action, sequence));
            } else packets.add(ErrorPackets.rejected(sequence, ErrorCode.NOT_ENOUGH_CREDIT));
        } else if (action == PacketType.SPACE_ACTION
                && (state == Session.GameState.NORMAL_BETTED || state == Session.GameState.REPLAY_READY)) {
            capturePreSpinPresentation(ms, before);
            spins = leverNormal(values, ms, before, setting, forcedEntry);
            lever = true;
            packets.add(accepted(action, sequence));
        } else if (action == PacketType.SPACE_ACTION && state == Session.GameState.BIG_READY) {
            var result = balance(before).bet(NoLcdOdds.BET);
            putBalance(values, result.balance());
            if (result.accepted()) {
                bet = NoLcdOdds.BET;
                values.put("game_state", "BIG_BETTED");
                values.put("current_bet", NoLcdOdds.BET);
                values.put("pay_display", 0);
                packets.add(accepted(action, sequence));
            } else packets.add(ErrorPackets.rejected(sequence, ErrorCode.NOT_ENOUGH_CREDIT));
        } else if (action == PacketType.SPACE_ACTION && state == Session.GameState.BIG_BETTED) {
            capturePreSpinPresentation(ms, before);
            leverAt(values, ms, before, setting);
            lever = true;
            packets.add(accepted(action, sequence));
        } else if (isSpinning(state) && Set.of(PacketType.SPACE_ACTION, PacketType.STOP_LEFT,
                PacketType.STOP_CENTER, PacketType.STOP_RIGHT).contains(action)) {
            Motion motion = motions.get(before.id());
            if (motion == null || !motion.spin.toString().equals(before.text("spin_id")))
                throw new DomainException("SPIN_MISMATCH");
            NoLcdRound round = round(before, motion);
            round.begin(motion.started);
            var body = before.identity();
            body.addProperty("clientSequence", sequence);
            if (clientPressedIndex != null) body.addProperty("pressedIndex", clientPressedIndex);
            var stop = round.receive(before.player(), Envelope.current(action, body), receivedNanos, ping);
            packets.addAll(stop.packets());
            if (stop.accepted()) {
                values.put("stopped_mask", round.stoppedMask());
                saveHistory(ms, round.history());
                for (var reel : Reel.values())
                    values.put("display_" + reel.name().toLowerCase(Locale.ROOT) + "_stop", round.display().stop(reel));
                sample(values, motion, receivedNanos);
                int delay = stop.choice().durationMs();
                if (stop.tenpaiSound()) {
                    JsonObject b = new JsonObject();
                    b.addProperty("spinId", before.text("spin_id"));
                    scheduled.add(new Scheduled(delay, Envelope.current(PacketType.TENPAI_SOUND, b)));
                }
                if (round.stoppedMask() == 7) {
                    finished = true;
                    publicDelay = delay;
                    Finish finish = finish(values, ms, before, setting, round, scheduled, delay);
                    payout = finish.payout;
                    bonusStarted = finish.bonusStarted;
                    bonusEnded = finish.bonusEnded;
                }
                saveState(values, ms);
            }
        } else packets.add(ErrorPackets.rejected(sequence, ErrorCode.INVALID_STATE));

        if (lever && !"NONE".equals(text(ms, "noLcdSpinTarget", "NONE"))) {
            // Reverse-spin announcement: server-driven automatic stop of all
            // three reels at once (HyperDog AT_ENTRY_RED7 precedent); the
            // player never presses a stop button for these spins.
            Finish finish = autoFinish(values, ms, before, setting, afterStart, scheduled);
            finished = true;
            publicDelay = AUTO_STOP_DELAY_MS;
            payout = finish.payout;
            bonusStarted = finish.bonusStarted;
            bonusEnded = finish.bonusEnded;
        }
        if (lever) saveState(values, ms);
        return new GameTransition(UUID.randomUUID(), before, new Session(values), bet, payout, spins, finished,
                lever, bonusStarted, bonusEnded, publicDelay, packets, afterStart, scheduled, null);
    }

    private record Finish(int payout, String bonusStarted, boolean bonusEnded) {}

    /** Reverse-spin announcement reels all stop together after this delay. */
    static final int AUTO_STOP_DELAY_MS = ReelMotion.Profile.REVERSE_FAST.clientDelayMs();

    /** Lever outside the AT: middle cherry, omen entry, omen game or ordinary game. Returns normal spins. */
    private int leverNormal(Map<String, Object> values, JsonObject ms, Session before, int setting, String forcedEntry) {
        SplittableRandom rng = random.gameplay(before.machine());
        String phase = text(ms, "noLcdPhase", "NORMAL");
        if (phase.equals("OMEN")) {
            boolean bonus = bool(ms, "noLcdOmenBonus");
            boolean strong = "STRONG".equals(text(ms, "noLcdOmenKind", "WEAK"));
            NoLcdControl.Omen omen = strong ? NoLcdControl.Omen.STRONG : NoLcdControl.Omen.WEAK;
            int remaining = integer(ms, "noLcdOmenRemaining", 0);
            if (bonus && (integer(ms, "noLcdAnnounceIn", 0) <= 1 || remaining <= 1)) {
                beginSpin(values, ms, before, NoLcdRole.MISS, NoLcdControl.Target.RED7, 0, false,
                        ReelMotion.Profile.REVERSE_FAST, "NORMAL_SPINNING", "OMEN_ANNOUNCE", omen, true);
                return 1;
            }
            NoLcdRole role = strong ? NoLcdOdds.drawStrongOmenRole(rng) : NoLcdOdds.drawWeakOmenRole(rng);
            if (!bonus && remaining <= 1 && role.rare()) {
                // Final omen game: draw the upgrade now, at lever time. If it
                // succeeds this game itself becomes the announcement spin, so
                // the announcement always lands inside the 32 omen games and
                // the remaining count never has to be extended (which would
                // reveal the held bonus). The rare role's payout is not shown
                // on the announcement spin.
                int rare = integer(ms, "noLcdOmenRare", 0) + 1;
                double upgrade = strong ? NoLcdOdds.STRONG_UPGRADE_RATE : NoLcdOdds.weakUpgradeRate(setting);
                if (rare >= 3 || NoLcdOdds.chance(rng, upgrade)) {
                    ms.addProperty("noLcdOmenRare", rare);
                    ms.addProperty("noLcdOmenBonus", true);
                    ms.addProperty("noLcdAnnounceIn", 1);
                    beginSpin(values, ms, before, NoLcdRole.MISS, NoLcdControl.Target.RED7, 0, false,
                            ReelMotion.Profile.REVERSE_FAST, "NORMAL_SPINNING", "OMEN_ANNOUNCE", omen, true);
                    return 1;
                }
            }
            int tenpai = 0;
            if (role == NoLcdRole.MISS) {
                double roll = rng.nextDouble();
                double triple = NoLcdOdds.tenpaiTripleDrawRate(strong, bonus);
                if (roll < triple) tenpai = 3;
                else if (roll < triple + NoLcdOdds.tenpaiDoubleDrawRate(strong, bonus)) tenpai = 2;
            }
            boolean weird = bonus && NoLcdOdds.chance(rng, NoLcdOdds.WEIRD_RIGHT_RATE);
            beginSpin(values, ms, before, role, NoLcdControl.Target.NONE, tenpai, weird,
                    ReelMotion.Profile.NORMAL, "NORMAL_SPINNING", "OMEN", omen, bonus);
            return 1;
        }
        // A rare role on the previous game can hold an omen entry for this
        // game (75% of entries; see NoLcdOdds). The held entry is internal
        // state only: the public phase stays NORMAL until this lever starts
        // the reverse-spin entry, so nothing shows before the reels move.
        // It takes precedence over every other draw on this lever, including
        // the forced-entry test hook, so a held right is never silently
        // dropped or queued behind another omen.
        String pending = text(ms, "noLcdPendingOmen", "");
        if ("WEAK".equals(pending) || "STRONG".equals(pending)) {
            ms.remove("noLcdPendingOmen");
            beginOmenEntry(values, ms, before, rng, pending);
            return 1;
        }
        if (forcedEntry != null) {
            // Test hook: immediate entry on this lever, as before the split.
            if ("MIDDLE_CHERRY".equals(forcedEntry)) {
                beginSpin(values, ms, before, NoLcdRole.MIDDLE_CHERRY, NoLcdControl.Target.NONE, 0, false,
                        ReelMotion.Profile.NORMAL, "NORMAL_SPINNING", "MIDDLE_CHERRY", NoLcdControl.Omen.NONE, false);
            } else if ("WEAK".equals(forcedEntry) || "STRONG".equals(forcedEntry)) {
                beginOmenEntry(values, ms, before, rng, forcedEntry);
            } else {
                beginNormalRole(values, ms, before, rng, setting);
            }
            return 1;
        }
        switch (NoLcdOdds.drawNormalLever(rng, setting)) {
            case MIDDLE_CHERRY -> beginSpin(values, ms, before, NoLcdRole.MIDDLE_CHERRY,
                    NoLcdControl.Target.NONE, 0, false, ReelMotion.Profile.NORMAL, "NORMAL_SPINNING",
                    "MIDDLE_CHERRY", NoLcdControl.Omen.NONE, false);
            // Nazo entries (25%): reverse-spin entry on the lever that drew it.
            case NAZO_WEAK -> beginOmenEntry(values, ms, before, rng, "WEAK");
            case NAZO_STRONG -> beginOmenEntry(values, ms, before, rng, "STRONG");
            case ROLE -> beginNormalRole(values, ms, before, rng, setting);
        }
        return 1;
    }

    /**
     * Ordinary normal game. A rare role (internal role, whether or not the
     * player collects it) may hold a weak/strong omen entry for the next
     * game; the held entry stays in machine_state_json and out of the
     * public state until that next lever reverse-spins into the omen.
     */
    private void beginNormalRole(Map<String, Object> values, JsonObject ms, Session before,
                                 SplittableRandom rng, int setting) {
        NoLcdRole role = NoLcdOdds.drawNormalRole(rng);
        if (role.rare()) {
            NoLcdOdds.PendingOmen trigger = NoLcdOdds.drawRareTrigger(rng, setting);
            if (trigger != NoLcdOdds.PendingOmen.NONE)
                ms.addProperty("noLcdPendingOmen", trigger.name());
        }
        beginSpin(values, ms, before, role, NoLcdControl.Target.NONE, 0, false,
                ReelMotion.Profile.NORMAL, "NORMAL_SPINNING", "NORMAL", NoLcdControl.Omen.NONE, false);
    }

    /** Reverse-spin omen entry: BAR (weak) or STRONG_BAR (strong) alignment. */
    private void beginOmenEntry(Map<String, Object> values, JsonObject ms, Session before,
                                SplittableRandom rng, String kind) {
        boolean strong = kind.equals("STRONG");
        ms.addProperty("noLcdPhase", "OMEN");
        ms.addProperty("noLcdOmenKind", kind);
        ms.addProperty("noLcdOmenRemaining", NoLcdOdds.OMEN_GAMES);
        ms.addProperty("noLcdOmenRare", 0);
        boolean bonus = NoLcdOdds.chance(rng, strong ? NoLcdOdds.STRONG_DEFAULT_WIN : NoLcdOdds.WEAK_DEFAULT_WIN);
        ms.addProperty("noLcdOmenBonus", bonus);
        ms.addProperty("noLcdAnnounceIn", bonus ? 1 + rng.nextInt(NoLcdOdds.OMEN_GAMES) : 0);
        beginSpin(values, ms, before, NoLcdRole.MISS,
                strong ? NoLcdControl.Target.STRONG_BAR : NoLcdControl.Target.BAR, 0, false,
                ReelMotion.Profile.REVERSE_FAST, "NORMAL_SPINNING", "OMEN_ENTRY",
                strong ? NoLcdControl.Omen.STRONG : NoLcdControl.Omen.WEAK, bonus);
    }

    /** Lever inside the AT: red set, continuation judge or blue set. */
    private void leverAt(Map<String, Object> values, JsonObject ms, Session before, int setting) {
        SplittableRandom rng = random.gameplay(before.machine());
        String phase = text(ms, "noLcdPhase", "AT_RED");
        switch (phase) {
            case "AT_JUDGE" -> {
                boolean hit = NoLcdOdds.chance(rng, NoLcdOdds.judgeHitRate(setting));
                ms.addProperty("noLcdSpinJudgeHit", hit);
                beginSpin(values, ms, before, hit ? NoLcdRole.BELL : NoLcdRole.MISS, NoLcdControl.Target.NONE,
                        0, false, ReelMotion.Profile.NORMAL, "BIG_SPINNING", "AT_JUDGE", NoLcdControl.Omen.NONE, false);
            }
            case "AT_BLUE" -> {
                if ("BLUE7".equals(text(ms, "noLcdSetEntry", ""))) {
                    ms.remove("noLcdSetEntry");
                    beginSpin(values, ms, before, NoLcdRole.MISS, NoLcdControl.Target.BLUE7, 0, false,
                            ReelMotion.Profile.REVERSE_FAST, "BIG_SPINNING", "AT_BLUE", NoLcdControl.Omen.NONE, false);
                } else if (NoLcdOdds.chance(rng, NoLcdOdds.BLUE_STOCK_RATE)) {
                    beginSpin(values, ms, before, NoLcdRole.MISS, NoLcdControl.Target.BLUE7, 0, false,
                            ReelMotion.Profile.REVERSE_FAST, "BIG_SPINNING", "BLUE_STOCK", NoLcdControl.Omen.NONE, false);
                } else {
                    beginSpin(values, ms, before, NoLcdRole.BELL, NoLcdControl.Target.NONE, 0, false,
                            ReelMotion.Profile.NORMAL, "BIG_SPINNING", "AT_BLUE", NoLcdControl.Omen.NONE, false);
                }
            }
            default -> {
                if ("RED7".equals(text(ms, "noLcdSetEntry", ""))) {
                    ms.remove("noLcdSetEntry");
                    beginSpin(values, ms, before, NoLcdRole.MISS, NoLcdControl.Target.RED7, 0, false,
                            ReelMotion.Profile.REVERSE_FAST, "BIG_SPINNING", "AT_RED", NoLcdControl.Omen.NONE, false);
                } else {
                    beginSpin(values, ms, before, NoLcdRole.BELL, NoLcdControl.Target.NONE, 0, false,
                            ReelMotion.Profile.NORMAL, "BIG_SPINNING", "AT_RED", NoLcdControl.Omen.NONE, false);
                }
            }
        }
    }

    /**
     * Finish a reverse-spin announcement spin without any stop input: all
     * three reels stop simultaneously on the target display. The spin is
     * completed in the lever transition; SPIN_START goes out immediately and
     * the three automatic REEL_STOP packets share one scheduled delay.
     */
    private Finish autoFinish(Map<String, Object> values, JsonObject ms, Session before, int setting,
                              List<Envelope> afterStart, List<Scheduled> scheduled) {
        String spinId = (String) values.get("spin_id");
        String mode = "BIG_SPINNING".equals(values.get("game_state")) ? "BIG" : "NORMAL";
        // finish() -> clearSpin() removes the noLcdPreSpin* fields, so the
        // pre-spin presentation must be captured here, before finish(),
        // for the noLcdReverseDisplayed* record written after it.
        String preSpinPhase = ms.has("noLcdPreSpinPhase")
                ? ms.get("noLcdPreSpinPhase").getAsString() : null;
        int preSpinRemaining = preSpinPhase == null ? 0 : ms.get("noLcdPreSpinRemaining").getAsInt();
        boolean preSpinBlueStockLamp = preSpinPhase != null
                && ms.get("noLcdPreSpinBlueStockLamp").getAsBoolean();
        boolean preSpinLampOn = preSpinPhase != null && ms.get("noLcdPreSpinLampOn").getAsBoolean();
        NoLcdControl.Target target = NoLcdControl.Target.valueOf(text(ms, "noLcdSpinTarget", "NONE"));
        NoLcdRole role = NoLcdRole.valueOf(text(ms, "noLcdSpinRole", "MISS"));
        boolean omenEntry = "OMEN_ENTRY".equals(text(ms, "noLcdSpinKind", ""));
        double[] starts = new double[3];
        int[] stops = new int[3];
        for (Reel reel : Reel.values()) {
            String name = reel.name().toLowerCase(Locale.ROOT);
            starts[reel.ordinal()] = ((Number) values.get("phase_" + name)).doubleValue();
            stops[reel.ordinal()] = NoLcdControl.forcedStop(reel, target.middle(reel));
            values.put("display_" + name + "_stop", stops[reel.ordinal()]);
            values.put("phase_" + name, (double) stops[reel.ordinal()]);
        }
        values.put("stopped_mask", 7);
        SkillStopHistory history = new SkillStopHistory(stops.clone(), stops.clone(), new int[]{0, 1, 2});
        saveHistory(ms, history);
        NoLcdRound round = new NoLcdRound(solver, spinContext(ms, role, target, 0, false), history,
                new ReelRound.Identity(before.player(), before.id(), before.machine(), UUID.fromString(spinId)),
                ReelMotion.Profile.REVERSE_FAST, mode, starts,
                new StopTriplet(stops[0], stops[1], stops[2]), before.sequence(), main);
        for (Reel reel : Reel.values()) {
            JsonObject stop = new JsonObject();
            stop.addProperty("spinId", spinId);
            stop.addProperty("reel", reel.name());
            stop.addProperty("pressedIndex", stops[reel.ordinal()]);
            stop.addProperty("stopIndex", stops[reel.ordinal()]);
            stop.addProperty("slip", 0);
            stop.addProperty("durationMs", 0);
            stop.addProperty("automatic", true);
            stop.add("nextStopHints", new JsonObject());
            scheduled.add(new Scheduled(AUTO_STOP_DELAY_MS, Envelope.current(PacketType.REEL_STOP, stop)));
        }
        Finish finish = finish(values, ms, before, setting, round, scheduled, AUTO_STOP_DELAY_MS);
        JsonObject start = new JsonObject();
        start.addProperty("sessionId", before.id().toString());
        start.addProperty("machineId", before.machine());
        start.addProperty("spinId", spinId);
        start.addProperty("mode", mode);
        start.addProperty("animation", ReelMotion.Profile.REVERSE_FAST.name());
        JsonObject phases = new JsonObject();
        for (Reel reel : Reel.values())
            phases.addProperty(reel.name().toLowerCase(Locale.ROOT), starts[reel.ordinal()]);
        start.add("startPhase", phases);
        start.addProperty("stopEnableAfterMs", AUTO_STOP_DELAY_MS);
        start.add("stopHints", new JsonObject());
        // SPIN_START must carry the post-transition phase: the client's
        // reverse-trajectory correction keys its target alignment off it
        // (entry OMEN_*, announcement AT_RED, set entry AT_RED/AT_BLUE).
        // finish() has already mutated ms, but values still holds the
        // pre-lever machine_state_json until plan() saves it, so save here
        // before deriving the public state.
        saveState(values, ms);
        JsonObject publicState = new Session(values).publicState();
        // Spectators who only see a snapshot during the 700 ms reverse spin
        // (new viewer, data-lamp refresh) would otherwise get the finished
        // aligned stops with no animation and see the reels jump. Record
        // when the reverse presentation started, which alignment it lands
        // on, and whether it is the omen-entry spin (chance-lamp blink), so
        // a snapshot can reconstruct the same trajectory the owner sees.
        // These are public presentation facts only: the alignment and the
        // entry are already visible from the SPIN_START phase.
        ms.addProperty("noLcdReverseStartMs", System.currentTimeMillis());
        ms.addProperty("noLcdReverseEntry", omenEntry);
        // Pre-spin display for spectators joining inside the window: the
        // snapshot otherwise carries post-transition lamp/blue-icon state
        // up to 700 ms before the reels visually stop.
        if (preSpinPhase != null) {
            ms.addProperty("noLcdReverseDisplayedPhase", preSpinPhase);
            ms.addProperty("noLcdReverseDisplayedRemaining", preSpinRemaining);
            ms.addProperty("noLcdReverseDisplayedBlueStockLamp", preSpinBlueStockLamp);
            ms.addProperty("noLcdReverseDisplayedLampOn", preSpinLampOn);
        }
        if (publicState.has("noLcdPhase"))
            ms.addProperty("noLcdReversePhase", publicState.get("noLcdPhase").getAsString());
        saveState(values, ms);
        publicState = new Session(values).publicState();
        for (String key : List.of("noLcdPhase", "noLcdRemaining", "noLcdBlueStockLamp",
                "noLcdReverseStartMs", "noLcdReverseEntry", "noLcdReversePhase"))
            if (publicState.has(key)) start.add(key, publicState.get(key));
        afterStart.add(Envelope.current(PacketType.SPIN_START, start));
        return finish;
    }

    private Finish finish(Map<String, Object> values, JsonObject ms, Session before, int setting,
                          NoLcdRound round, List<Scheduled> scheduled, int delay) {
        SplittableRandom rng = random.gameplay(before.machine());
        String kind = text(ms, "noLcdSpinKind", "NORMAL");
        NoLcdRole role = NoLcdRole.valueOf(text(ms, "noLcdSpinRole", "MISS"));
        var outcome = round.outcome();
        int payout = 0;
        String bonusStarted = null;
        boolean bonusEnded = false;
        values.put("current_bet", 0);
        switch (kind) {
            case "NORMAL" -> {
                payout = outcome.payout();
                values.put("game_state", outcome.replay() ? "REPLAY_READY" : "SEATED_READY");
                if (outcome.replay()) values.put("current_bet", NoLcdOdds.BET);
            }
            case "OMEN_ENTRY" -> values.put("game_state", "SEATED_READY");
            case "OMEN" -> {
                payout = outcome.payout();
                int remaining = Math.max(0, integer(ms, "noLcdOmenRemaining", 0) - 1);
                boolean bonus = bool(ms, "noLcdOmenBonus");
                if (bonus) ms.addProperty("noLcdAnnounceIn", Math.max(1, integer(ms, "noLcdAnnounceIn", 1) - 1));
                if (!bonus && role.rare()) {
                    int rare = integer(ms, "noLcdOmenRare", 0) + 1;
                    ms.addProperty("noLcdOmenRare", rare);
                    boolean strong = "STRONG".equals(text(ms, "noLcdOmenKind", "WEAK"));
                    double upgrade = strong ? NoLcdOdds.STRONG_UPGRADE_RATE : NoLcdOdds.weakUpgradeRate(setting);
                    // remaining == 0 is the final omen game: its upgrade was
                    // already drawn at lever time (and would have turned that
                    // game into the announcement), so never draw again here
                    // and never extend the remaining count past 32 games.
                    if (remaining > 0 && (rare >= 3 || NoLcdOdds.chance(rng, upgrade))) {
                        bonus = true;
                        ms.addProperty("noLcdOmenBonus", true);
                        ms.addProperty("noLcdAnnounceIn", 1 + rng.nextInt(remaining));
                    }
                }
                ms.addProperty("noLcdOmenRemaining", remaining);
                if (remaining == 0 && !bonus) {
                    ms.addProperty("noLcdPhase", "NORMAL");
                    ms.remove("noLcdOmenKind");
                }
                values.put("game_state", outcome.replay() ? "REPLAY_READY" : "SEATED_READY");
                if (outcome.replay()) values.put("current_bet", NoLcdOdds.BET);
            }
            case "OMEN_ANNOUNCE" -> {
                ms.addProperty("noLcdPhase", "AT_RED");
                ms.addProperty("noLcdAtRemaining", NoLcdOdds.RED_SET_GAMES);
                ms.remove("noLcdOmenKind");
                bonusStarted = startAt(values, scheduled, delay, "REG");
            }
            case "MIDDLE_CHERRY" -> {
                ms.addProperty("noLcdPhase", "AT_BLUE");
                ms.addProperty("noLcdAtRemaining", NoLcdOdds.BLUE_SET_GAMES);
                ms.addProperty("noLcdBlueSets", 1); // one set held in total: spec average ~3300
                ms.addProperty("noLcdSetEntry", "BLUE7");
                bonusStarted = startAt(values, scheduled, delay, "BIG");
            }
            case "AT_RED" -> {
                payout = NoLcdOdds.SET_PAYOUT;
                values.put("bonus_type", "REG");
                int remaining = integer(ms, "noLcdAtRemaining", 0) - 1;
                if (remaining <= 0) toJudge(ms);
                else ms.addProperty("noLcdAtRemaining", remaining);
                values.put("game_state", "BIG_READY");
            }
            case "AT_BLUE", "BLUE_STOCK" -> {
                payout = NoLcdOdds.SET_PAYOUT;
                values.put("bonus_type", "BIG");
                // Each stock acquired during a blue set is one BIG. The
                // initial stock was counted on blue entry, and consuming a
                // stocked set (AT_BLUE set boundary) does not recount it.
                // No BONUS_START packet here: the blue set (and its BGM) is
                // already running, only the statistics判定 is new.
                if (kind.equals("BLUE_STOCK")) bonusStarted = "BIG";
                int sets = integer(ms, "noLcdBlueSets", 1) + (kind.equals("BLUE_STOCK") ? 1 : 0);
                int remaining = integer(ms, "noLcdAtRemaining", 0) - 1;
                if (remaining <= 0) {
                    sets--;
                    if (sets > 0) {
                        ms.addProperty("noLcdAtRemaining", NoLcdOdds.BLUE_SET_GAMES);
                        ms.addProperty("noLcdBlueSets", sets);
                    } else {
                        ms.addProperty("noLcdBlueSets", 0);
                        toJudge(ms);
                    }
                } else {
                    ms.addProperty("noLcdAtRemaining", remaining);
                    ms.addProperty("noLcdBlueSets", sets);
                }
                values.put("game_state", "BIG_READY");
            }
            case "AT_JUDGE" -> {
                payout = NoLcdOdds.JUDGE_PAYOUT;
                boolean hit = bool(ms, "noLcdJudgeHit") || bool(ms, "noLcdSpinJudgeHit");
                ms.addProperty("noLcdJudgeHit", hit);
                int remaining = integer(ms, "noLcdAtRemaining", 0) - 1;
                if (remaining > 0) {
                    ms.addProperty("noLcdAtRemaining", remaining);
                    values.put("game_state", "BIG_READY");
                } else if (hit) {
                    // Continuation grants a new set, counted like the first:
                    // a red set is one more REG, entering blue holds one
                    // stock and is one BIG. BONUS_START carries the判定 so
                    // the client BGM follows the set type (REG/BIG).
                    String type;
                    if (NoLcdOdds.chance(rng, NoLcdOdds.blueTransitionRate(setting))) {
                        ms.addProperty("noLcdPhase", "AT_BLUE");
                        ms.addProperty("noLcdAtRemaining", NoLcdOdds.BLUE_SET_GAMES);
                        ms.addProperty("noLcdBlueSets", 1);
                        ms.addProperty("noLcdSetEntry", "BLUE7");
                        type = "BIG";
                    } else {
                        ms.addProperty("noLcdPhase", "AT_RED");
                        ms.addProperty("noLcdAtRemaining", NoLcdOdds.RED_SET_GAMES);
                        ms.addProperty("noLcdSetEntry", "RED7");
                        type = "REG";
                    }
                    ms.addProperty("noLcdJudgeHit", false);
                    values.put("game_state", "BIG_READY");
                    values.put("bonus_type", type);
                    bonusStarted = type;
                    JsonObject b = new JsonObject();
                    b.addProperty("bonusType", type);
                    scheduled.add(new Scheduled(delay, Envelope.current(PacketType.BONUS_START, b)));
                } else {
                    ms.addProperty("noLcdPhase", "NORMAL");
                    ms.addProperty("noLcdJudgeHit", false);
                    bonusEnded = true;
                    values.put("game_state", "SEATED_READY");
                    values.put("bonus_payout_count", 0);
                    // End判定 is the last set's type, carried in bonus_type
                    // through the judge. Sessions saved before this判定
                    // existed carry "BIG" (or nothing); keep that as-is.
                    String endType = before.text("bonus_type");
                    values.put("bonus_type", null);
                    JsonObject b = new JsonObject();
                    b.addProperty("bonusType",
                            "REG".equals(endType) || "BIG".equals(endType) ? endType : "BIG");
                    scheduled.add(new Scheduled(delay, Envelope.current(PacketType.BONUS_END, b)));
                }
            }
            default -> throw new IllegalStateException("spin kind " + kind);
        }
        if (payout > 0) {
            putBalance(values, balance(before).payout(payout));
            if (kind.startsWith("AT_") || kind.equals("BLUE_STOCK"))
                values.put("bonus_payout_count", Math.addExact(before.number("bonus_payout_count"), payout));
            scheduled.add(new Scheduled(delay, Envelope.current(PacketType.PAYOUT, new JsonObject())));
        }
        values.put("pay_display", payout);
        // PIRI CHANCE lamp: lit exactly while an omen is running with the
        // bonus already held. That covers a default win at entry and an
        // upgrade won during the omen, and it goes out on the announcement
        // spin, when a fake omen ends, and throughout the AT. The client
        // blinks it during the entry reverse spin itself; the public state
        // carrying this value is delayed until that spin stops, so a fake
        // omen shows blink-then-dark and a real one blink-then-lit.
        boolean lampOn = "OMEN".equals(text(ms, "noLcdPhase", "NORMAL")) && bool(ms, "noLcdOmenBonus");
        values.put("lamp_on", lampOn ? 1 : 0);
        values.put("notice_state", bonusStarted != null ? "ON" : "NONE");
        clearSpin(values, ms);
        return new Finish(payout, bonusStarted, bonusEnded);
    }

    private static void toJudge(JsonObject ms) {
        ms.addProperty("noLcdPhase", "AT_JUDGE");
        ms.addProperty("noLcdAtRemaining", NoLcdOdds.JUDGE_GAMES);
        ms.addProperty("noLcdJudgeHit", false);
    }

    private static String startAt(Map<String, Object> values, List<Scheduled> scheduled, int delay,
                                  String type) {
        values.put("game_state", "BIG_READY");
        values.put("bonus_type", type);
        values.put("bonus_payout_count", 0);
        JsonObject b = new JsonObject();
        b.addProperty("bonusType", type);
        scheduled.add(new Scheduled(delay, Envelope.current(PacketType.BONUS_START, b)));
        return type;
    }

    public static boolean blueStockLamp(JsonObject ms) {
        return ms != null && "AT_BLUE".equals(text(ms, "noLcdPhase", ""))
                && integer(ms, "noLcdBlueSets", 0) > 1;
    }

    @Override
    public List<Envelope> committed(GameTransition action, long sentNanos) {
        main.requireMainThread();
        var packets = new ArrayList<>(action.packets());
        Session after = action.after();
        if (action.finished()) motions.remove(after.id());
        if (action.publicDelayMs() == 0)
            packets.add(Envelope.current(PacketType.PUBLIC_STATE, after.publicState()));
        if (action.lever() && !action.finished()) packets.add(start(after, sentNanos, profile(after)));
        packets.addAll(action.afterStart());
        return List.copyOf(packets);
    }

    @Override
    public List<Scheduled> scheduled(GameTransition action) {
        main.requireMainThread();
        var result = new ArrayList<Scheduled>();
        if (action.publicDelayMs() > 0)
            result.add(new Scheduled(action.publicDelayMs(),
                    Envelope.current(PacketType.PUBLIC_STATE, action.after().publicState())));
        result.addAll(action.scheduled());
        return List.copyOf(result);
    }

    @Override
    public Optional<Envelope> resume(Session saved, long sentNanos) {
        main.requireMainThread();
        return isSpinning(saved.state())
                ? Optional.of(start(saved, sentNanos, ReelMotion.Profile.RESUME_NORMAL)) : Optional.empty();
    }

    private Envelope start(Session saved, long now, ReelMotion.Profile profile) {
        Motion motion = new Motion(UUID.fromString(saved.text("spin_id")), phase(saved, "left"),
                phase(saved, "center"), phase(saved, "right"), profile, now);
        motions.put(saved.id(), motion);
        Envelope start = round(saved, motion).begin(now);
        JsonObject body = start.payload();
        JsonObject publicState = saved.publicState();
        for (String key : List.of("noLcdPhase", "noLcdRemaining", "noLcdBlueStockLamp"))
            if (publicState.has(key)) body.add(key, publicState.get(key));
        return Envelope.current(start.packetType(), body);
    }

    @Override
    public Session capture(Session saved, long now) {
        main.requireMainThread();
        Motion motion = motions.get(saved.id());
        if (motion == null || !isSpinning(saved.state())) return saved;
        var values = new LinkedHashMap<>(saved.snapshot());
        sample(values, motion, now);
        return new Session(values);
    }

    @Override
    public void forget(UUID session) {
        main.requireMainThread();
        motions.remove(session);
    }

    private void beginSpin(Map<String, Object> values, JsonObject ms, Session before, NoLcdRole role,
                           NoLcdControl.Target target, int tenpai, boolean weird, ReelMotion.Profile profile,
                           String nextState, String kind, NoLcdControl.Omen omen, boolean bonusHeld) {
        values.put("game_state", nextState);
        values.put("spin_id", UUID.randomUUID().toString());
        values.put("internal_role", role.name());
        values.put("premium_type", null);
        // bonus_type is the statistics判定 of the current/last set, not the
        // BIG_* session-state family: red sets REG, blue sets BIG, and the
        // judge keeps the type of the set it follows.
        values.put("bonus_type", switch (kind) {
            case "AT_RED" -> "REG";
            case "AT_BLUE", "BLUE_STOCK" -> "BIG";
            case "AT_JUDGE" -> {
                Object carried = values.get("bonus_type");
                yield "REG".equals(carried) || "BIG".equals(carried) ? carried : "BIG";
            }
            default -> null;
        });
        values.put("stopped_mask", 0);
        values.put("motion_profile", profile.name());
        values.put("pay_display", 0);
        ms.addProperty("noLcdSpinRole", role.name());
        ms.addProperty("noLcdSpinTarget", target.name());
        ms.addProperty("noLcdSpinTenpai", tenpai);
        ms.addProperty("noLcdSpinWeird", weird);
        ms.addProperty("noLcdSpinKind", kind);
        ms.addProperty("noLcdSpinOmen", omen.name());
        ms.addProperty("noLcdSpinBonus", bonusHeld);
        // AT set games and judge hits display bell fixed with fixed payout,
        // so the solver guarantees the bell alignment (final stop may
        // slide one extra symbol when needed).
        ms.addProperty("noLcdSpinGuaranteeBell",
                role == NoLcdRole.BELL && (kind.equals("AT_RED") || kind.equals("AT_BLUE")
                        || kind.equals("AT_JUDGE")));
        // A new spin supersedes the previous reverse presentation record;
        // autoFinish re-records it for reverse spins after finish().
        ms.remove("noLcdReverseStartMs");
        ms.remove("noLcdReverseEntry");
        ms.remove("noLcdReversePhase");
        ms.remove("noLcdReverseDisplayedPhase");
        ms.remove("noLcdReverseDisplayedRemaining");
        ms.remove("noLcdReverseDisplayedBlueStockLamp");
        ms.remove("noLcdReverseDisplayedLampOn");
        saveHistory(ms, SkillStopHistory.empty());
        for (String reel : List.of("left", "center", "right"))
            values.put("phase_" + reel, (double) before.number("display_" + reel + "_stop"));
    }

    private static void capturePreSpinPresentation(JsonObject ms, Session before) {
        JsonObject publicState = before.publicState();
        ms.addProperty("noLcdPreSpinPhase",
                publicState.has("noLcdPhase") ? publicState.get("noLcdPhase").getAsString() : "NORMAL");
        ms.addProperty("noLcdPreSpinRemaining",
                publicState.has("noLcdRemaining") ? publicState.get("noLcdRemaining").getAsInt() : 0);
        ms.addProperty("noLcdPreSpinBlueStockLamp", publicState.has("noLcdBlueStockLamp")
                && publicState.get("noLcdBlueStockLamp").getAsBoolean());
        ms.addProperty("noLcdPreSpinLampOn",
                publicState.has("lampOn") && publicState.get("lampOn").getAsBoolean());
    }

    private static void clearSpin(Map<String, Object> values, JsonObject ms) {
        values.put("spin_id", null);
        values.put("internal_role", null);
        values.put("premium_type", null);
        values.put("motion_profile", null);
        ms.remove("noLcdSpinKind");
        ms.remove("noLcdSpinJudgeHit");
        ms.remove("noLcdSpinGuaranteeBell");
        ms.remove("noLcdPreSpinPhase");
        ms.remove("noLcdPreSpinRemaining");
        ms.remove("noLcdPreSpinBlueStockLamp");
        ms.remove("noLcdPreSpinLampOn");
    }

    private static boolean isSpinning(Session.GameState state) {
        return state == Session.GameState.NORMAL_SPINNING || state == Session.GameState.BIG_SPINNING;
    }

    private static ReelMotion.Profile profile(Session s) {
        String value = s.text("motion_profile");
        return value == null ? ReelMotion.Profile.NORMAL : ReelMotion.Profile.valueOf(value);
    }

    private void sample(Map<String, Object> values, Motion motion, long now) {
        double[] starts = motion.starts();
        int mask = ((Number) values.get("stopped_mask")).intValue();
        for (var reel : Reel.values()) {
            String name = reel.name().toLowerCase(Locale.ROOT);
            values.put("phase_" + name, (mask & reel.bit()) != 0
                    ? ((Number) values.get("display_" + name + "_stop")).doubleValue()
                    : ReelMotion.phase(motion.profile, starts[reel.ordinal()],
                            Math.max(0, (now - motion.started) / 1e9)));
        }
    }

    private NoLcdRound round(Session s, Motion m) {
        JsonObject ms = s.machineState();
        NoLcdControl.Context context = spinContext(ms,
                NoLcdRole.valueOf(text(ms, "noLcdSpinRole", "MISS")),
                NoLcdControl.Target.valueOf(text(ms, "noLcdSpinTarget", "NONE")),
                integer(ms, "noLcdSpinTenpai", 0), bool(ms, "noLcdSpinWeird"));
        String mode = s.state() == Session.GameState.BIG_SPINNING ? "BIG" : "NORMAL";
        return new NoLcdRound(solver, context, history(s),
                new ReelRound.Identity(s.player(), s.id(), s.machine(), m.spin), m.profile, mode, m.starts(),
                new StopTriplet((int) s.number("display_left_stop"), (int) s.number("display_center_stop"),
                        (int) s.number("display_right_stop")), s.sequence(), main);
    }

    /**
     * Internal control context for the current spin, including the omen
     * state at lever time. Spins saved before the spin-omen keys existed
     * fall back to deriving them from the omen phase, which does not change
     * during a spin.
     */
    private static NoLcdControl.Context spinContext(JsonObject ms, NoLcdRole role,
                                                     NoLcdControl.Target target, int tenpai, boolean weird) {
        NoLcdControl.Omen omen;
        boolean bonusHeld;
        if (ms != null && ms.has("noLcdSpinOmen")) {
            omen = NoLcdControl.Omen.valueOf(text(ms, "noLcdSpinOmen", "NONE"));
            bonusHeld = bool(ms, "noLcdSpinBonus");
        } else if ("OMEN".equals(text(ms, "noLcdPhase", "NORMAL"))) {
            omen = "STRONG".equals(text(ms, "noLcdOmenKind", "WEAK"))
                    ? NoLcdControl.Omen.STRONG : NoLcdControl.Omen.WEAK;
            bonusHeld = bool(ms, "noLcdOmenBonus");
        } else {
            omen = NoLcdControl.Omen.NONE;
            bonusHeld = false;
        }
        return new NoLcdControl.Context(role, target, tenpai, weird, omen, bonusHeld,
                bool(ms, "noLcdSpinGuaranteeBell"));
    }

    private static SkillStopHistory history(Session s) {
        JsonObject ms = s.machineState();
        if (ms == null || !ms.has("noLcdInputs")) return SkillStopHistory.empty();
        return new SkillStopHistory(array(ms, "noLcdInputs"), array(ms, "noLcdStops"), array(ms, "noLcdOrder"));
    }

    private static int[] array(JsonObject ms, String name) {
        JsonArray a = ms.getAsJsonArray(name);
        int[] out = new int[a.size()];
        for (int i = 0; i < out.length; i++) out[i] = a.get(i).getAsInt();
        return out;
    }

    private static JsonObject stateJson(Map<String, Object> values) {
        Object raw = values.get("machine_state_json");
        if (!(raw instanceof String text) || text.isBlank()) return new JsonObject();
        JsonObject parsed;
        try { parsed = JsonParser.parseString(text).getAsJsonObject(); }
        catch (RuntimeException invalid) { return new JsonObject(); }
        // Drop other machine families' keys (e.g. a HYPER_DOG "hyperDog"
        // snapshot left over from before a machine-type change). Keeping
        // them makes the persistence layer reject every NO_LCD save as a
        // HYPER_DOG_STATE_MISMATCH.
        JsonObject kept = new JsonObject();
        for (var entry : parsed.entrySet())
            if (entry.getKey().startsWith("noLcd")) kept.add(entry.getKey(), entry.getValue());
        return kept;
    }

    private static void saveState(Map<String, Object> values, JsonObject ms) {
        values.put("machine_state_json", ms.toString());
    }

    private static void saveHistory(JsonObject ms, SkillStopHistory history) {
        for (var item : Map.of("noLcdInputs", history.inputs(), "noLcdStops", history.stops(),
                "noLcdOrder", history.order()).entrySet()) {
            JsonArray a = new JsonArray();
            for (int n : item.getValue()) a.add(n);
            ms.add(item.getKey(), a);
        }
    }

    static String text(JsonObject ms, String key, String fallback) {
        return ms != null && ms.has(key) && !ms.get(key).isJsonNull() ? ms.get(key).getAsString() : fallback;
    }

    static int integer(JsonObject ms, String key, int fallback) {
        return ms != null && ms.has(key) ? ms.get(key).getAsInt() : fallback;
    }

    static boolean bool(JsonObject ms, String key) {
        return ms != null && ms.has(key) && ms.get(key).getAsBoolean();
    }

    private static double phase(Session s, String name) {
        return ((Number) s.snapshot().get("phase_" + name)).doubleValue();
    }

    public static GameRules.Balance balance(Session s) {
        return new GameRules.Balance(Math.toIntExact(s.number("credit")), s.number("held_medals"));
    }

    private static void putBalance(Map<String, Object> values, GameRules.Balance balance) {
        values.put("credit", balance.credit());
        values.put("held_medals", balance.held());
    }

    private static Envelope accepted(PacketType type, long sequence) {
        JsonObject b = new JsonObject();
        b.addProperty("clientSequence", sequence);
        b.addProperty("action", type.name());
        return Envelope.current(PacketType.ACTION_ACCEPTED, b);
    }
}
