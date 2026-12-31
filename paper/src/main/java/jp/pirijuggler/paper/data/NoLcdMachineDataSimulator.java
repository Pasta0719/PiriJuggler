package jp.pirijuggler.paper.data;

import com.google.gson.JsonObject;
import com.google.gson.JsonParser;
import jp.pirijuggler.common.reel.NoLcdControl;
import jp.pirijuggler.common.reel.NoLcdRole;
import jp.pirijuggler.common.reel.Reel;
import jp.pirijuggler.common.reel.SkillStopHistory;
import jp.pirijuggler.paper.game.NoLcdOdds;
import jp.pirijuggler.paper.machine.DomainException;

import java.nio.file.Path;
import java.sql.Connection;
import java.sql.DriverManager;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.Map;
import java.util.SplittableRandom;
import java.util.random.RandomGenerator;

/**
 * Admin-only synthetic play that advances the real current-period machine
 * data for NO_LCD, following SkillStopMachineDataSimulator. The state
 * machine mirrors NoLcdGame (rare-trigger pending entry, 32-game omen,
 * upgrade, announcement, red set / continuation judge / blue set) and
 * draws come from NoLcdOdds, so the mechanical payout stays the agreed
 * table. Statistics判定 mirrors NoLcdGame: each red-7 set is one REG
 * (announcement and every continuation red set) and each blue-7 stock is
 * one BIG when acquired (initial blue entry and every stock drawn during
 * a blue set; consuming a stocked set does not recount it). Stop play follows the SKILL_STOP precedent: on a skilled game
 * (skillPercent, default 80) the presses are the best follow plan for
 * the drawn role, otherwise random presses.
 */
public final class NoLcdMachineDataSimulator {
    private record Plan(int left, int center, int right) {}
    private static final Map<NoLcdControl.Context, Plan> BEST_PLANS = new HashMap<>();

    /** One simulated lever: wager, payout, counted bonus判定 (null/"REG"/"BIG"), AT end. */
    record Step(int bet, int payout, boolean atGame, String bonusStarted, boolean bonusEnded) {}

    static final class Cursor {
        String phase = "NORMAL"; // NORMAL, OMEN, AT_RED, AT_JUDGE, AT_BLUE
        boolean freeReplay;
        String pendingOmen = "";
        String omenKind = "";
        int omenRemaining;
        int omenRare;
        boolean omenBonus;
        int announceIn;
        int atRemaining;
        int blueSets;
        boolean judgeHit;
        String setEntry = "";

        static Cursor from(String raw) {
            Cursor c = new Cursor();
            if (raw == null || raw.isBlank()) return c;
            try {
                JsonObject j = JsonParser.parseString(raw).getAsJsonObject();
                if (j.has("kind") && !"NO_LCD".equals(j.get("kind").getAsString())) return c;
                c.phase = j.has("phase") ? j.get("phase").getAsString() : "NORMAL";
                c.freeReplay = j.has("freeReplay") && j.get("freeReplay").getAsBoolean();
                c.pendingOmen = j.has("pendingOmen") ? j.get("pendingOmen").getAsString() : "";
                c.omenKind = j.has("omenKind") ? j.get("omenKind").getAsString() : "";
                c.omenRemaining = j.has("omenRemaining") ? j.get("omenRemaining").getAsInt() : 0;
                c.omenRare = j.has("omenRare") ? j.get("omenRare").getAsInt() : 0;
                c.omenBonus = j.has("omenBonus") && j.get("omenBonus").getAsBoolean();
                c.announceIn = j.has("announceIn") ? j.get("announceIn").getAsInt() : 0;
                c.atRemaining = j.has("atRemaining") ? j.get("atRemaining").getAsInt() : 0;
                c.blueSets = j.has("blueSets") ? j.get("blueSets").getAsInt() : 0;
                c.judgeHit = j.has("judgeHit") && j.get("judgeHit").getAsBoolean();
                c.setEntry = j.has("setEntry") ? j.get("setEntry").getAsString() : "";
            } catch (RuntimeException ignored) {}
            return c;
        }

        String json() {
            JsonObject j = new JsonObject();
            j.addProperty("version", 1);
            j.addProperty("kind", "NO_LCD");
            j.addProperty("phase", phase);
            j.addProperty("freeReplay", freeReplay);
            j.addProperty("pendingOmen", pendingOmen);
            j.addProperty("omenKind", omenKind);
            j.addProperty("omenRemaining", omenRemaining);
            j.addProperty("omenRare", omenRare);
            j.addProperty("omenBonus", omenBonus);
            j.addProperty("announceIn", announceIn);
            j.addProperty("atRemaining", atRemaining);
            j.addProperty("blueSets", blueSets);
            j.addProperty("judgeHit", judgeHit);
            j.addProperty("setEntry", setEntry);
            return j.toString();
        }
    }

    public static MachineDataSimulator.Result run(Path databaseFile, int machineId, int setting, long games,
                                                  String period, RandomGenerator random, long now) throws Exception {
        return run(databaseFile, machineId, setting, games, period, random, now, 80);
    }

    public static MachineDataSimulator.Result run(Path databaseFile, int machineId, int setting, long games,
                                                  String period, RandomGenerator random, long now,
                                                  int skillPercent) throws Exception {
        if (databaseFile == null || random == null || period == null || period.isBlank())
            throw new IllegalArgumentException("simulation args");
        if (skillPercent < 0 || skillPercent > 100) throw new IllegalArgumentException("skillPercent");
        if (machineId < 1 || setting < 1 || setting > 6 || games < 1 || games > 100_000L)
            throw new IllegalArgumentException("simulation bounds");
        Class.forName("org.sqlite.JDBC");
        try (Connection db = DriverManager.getConnection("jdbc:sqlite:" + databaseFile.toAbsolutePath())) {
            try (var statement = db.createStatement()) {
                statement.execute("PRAGMA foreign_keys=ON");
                statement.execute("PRAGMA busy_timeout=5000");
            }
            db.setAutoCommit(false);
            try {
                if (!query(db, "SELECT session_id FROM player_sessions WHERE machine_id=? AND lifecycle IN ('ACTIVE','SUSPENDED_GRACE') LIMIT 1", machineId).isEmpty())
                    throw new DomainException("MACHINE_OCCUPIED");
                var rows = query(db, "SELECT total_games,big_count,reg_count,current_games,today_difference,today_max_difference FROM machine_period_stats WHERE machine_id=? AND business_period_id=?", machineId, period);
                if (rows.isEmpty()) throw new IllegalArgumentException("Missing machine stats");
                Map<String, Object> s = rows.getFirst();
                long total = n(s, "total_games"), big = n(s, "big_count"), reg = n(s, "reg_count"),
                        current = n(s, "current_games"), difference = n(s, "today_difference"),
                        max = n(s, "today_max_difference");
                long addedBig = 0, addedReg = 0, simulatedSpins = 0;
                String lastBonus = null;
                Long lastBonusAt = null;
                String cursorKey = cursorKey(period, machineId);
                Cursor cursor = Cursor.from(metadata(db, cursorKey));
                var control = new NoLcdControl();
                var rng = new SplittableRandom(random.nextLong());
                while (simulatedSpins < games) {
                    Step step = step(cursor, control, setting, skillPercent, rng);
                    simulatedSpins++;
                    difference = Math.addExact(difference, (long) step.payout() - step.bet());
                    max = Math.max(max, difference);
                    if (!step.atGame()) {
                        total++;
                        current++;
                        execute(db, "INSERT INTO graph_points(machine_id,business_period_id,game,difference,occurred_at) VALUES(?,?,?,?,?)",
                                machineId, period, total, difference, now + simulatedSpins);
                    }
                    if (step.bonusStarted() != null) {
                        if ("BIG".equals(step.bonusStarted())) { big++; addedBig++; }
                        else { reg++; addedReg++; }
                        // In-AT counts (continuation sets, blue stocks) have
                        // zero normal games since the previous counted bonus,
                        // matching GameStore; the first count keeps current.
                        execute(db, "INSERT INTO bonus_history(machine_id,business_period_id,bonus_type,games,occurred_at) VALUES(?,?,?,?,?)",
                                machineId, period, step.bonusStarted(), step.atGame() ? 0 : current,
                                now + simulatedSpins);
                        lastBonus = step.bonusStarted();
                        lastBonusAt = now + simulatedSpins;
                    }
                    if (step.bonusEnded()) {
                        current = 0;
                        execute(db, "INSERT INTO graph_points(machine_id,business_period_id,game,difference,occurred_at) VALUES(?,?,?,?,?)",
                                machineId, period, total, difference, now + simulatedSpins);
                    }
                }
                execute(db, "UPDATE machine_period_stats SET total_games=?,big_count=?,reg_count=?,current_games=?,today_difference=?,today_max_difference=?,last_bonus_type=COALESCE(?,last_bonus_type),last_bonus_at=CASE WHEN ? IS NULL THEN last_bonus_at ELSE ? END WHERE machine_id=? AND business_period_id=?",
                        total, big, reg, current, difference, max, lastBonus, lastBonus, lastBonusAt, machineId, period);
                putMetadata(db, cursorKey, cursor.json());
                db.commit();
                return new MachineDataSimulator.Result(machineId, setting, simulatedSpins, addedBig, addedReg, difference, max, current);
            } catch (Exception error) {
                db.rollback();
                throw error;
            } finally {
                db.setAutoCommit(true);
            }
        }
    }

    /** Pure simulation totals {bet, payout, regStarts, bigStarts} for payout checks. */
    static long[] simulate(int setting, long games, int skillPercent, long seed) {
        var cursor = new Cursor();
        var control = new NoLcdControl();
        var rng = new SplittableRandom(seed);
        long bet = 0, payout = 0, regStarts = 0, bigStarts = 0;
        for (long i = 0; i < games; i++) {
            Step step = step(cursor, control, setting, skillPercent, rng);
            bet += step.bet();
            payout += step.payout();
            if ("REG".equals(step.bonusStarted())) regStarts++;
            else if ("BIG".equals(step.bonusStarted())) bigStarts++;
        }
        return new long[]{bet, payout, regStarts, bigStarts};
    }

    /** Advance one lever, mirroring NoLcdGame lever + finish. */
    static Step step(Cursor c, NoLcdControl control, int setting, int skillPercent, SplittableRandom rng) {
        return switch (c.phase) {
            case "AT_RED", "AT_JUDGE", "AT_BLUE" -> stepAt(c, setting, rng);
            default -> stepNormal(c, control, setting, skillPercent, rng);
        };
    }

    private static Step stepNormal(Cursor c, NoLcdControl control, int setting, int skillPercent,
                                   SplittableRandom rng) {
        int bet = c.freeReplay ? 0 : NoLcdOdds.BET;
        c.freeReplay = false;
        if ("OMEN".equals(c.phase)) {
            boolean strong = "STRONG".equals(c.omenKind);
            if (c.omenBonus && (c.announceIn <= 1 || c.omenRemaining <= 1)) return announce(c, bet);
            NoLcdRole role = strong ? NoLcdOdds.drawStrongOmenRole(rng) : NoLcdOdds.drawWeakOmenRole(rng);
            if (!c.omenBonus && c.omenRemaining <= 1 && role.rare()) {
                int rare = c.omenRare + 1;
                double upgrade = strong ? NoLcdOdds.STRONG_UPGRADE_RATE : NoLcdOdds.weakUpgradeRate(setting);
                if (rare >= 3 || NoLcdOdds.chance(rng, upgrade)) {
                    c.omenRare = rare;
                    c.omenBonus = true;
                    return announce(c, bet);
                }
            }
            int tenpai = 0;
            if (role == NoLcdRole.MISS) {
                double roll = rng.nextDouble();
                double triple = NoLcdOdds.tenpaiTripleDrawRate(strong, c.omenBonus);
                if (roll < triple) tenpai = 3;
                else if (roll < triple + NoLcdOdds.tenpaiDoubleDrawRate(strong, c.omenBonus)) tenpai = 2;
            }
            boolean weird = c.omenBonus && NoLcdOdds.chance(rng, NoLcdOdds.WEIRD_RIGHT_RATE);
            var context = NoLcdControl.Context.omen(role,
                    strong ? NoLcdControl.Omen.STRONG : NoLcdControl.Omen.WEAK, tenpai, c.omenBonus, weird);
            var outcome = play(control, context, skillPercent, rng);
            int remaining = Math.max(0, c.omenRemaining - 1);
            if (c.omenBonus) c.announceIn = Math.max(1, c.announceIn - 1);
            if (!c.omenBonus && role.rare()) {
                int rare = c.omenRare + 1;
                c.omenRare = rare;
                double upgrade = strong ? NoLcdOdds.STRONG_UPGRADE_RATE : NoLcdOdds.weakUpgradeRate(setting);
                if (remaining > 0 && (rare >= 3 || NoLcdOdds.chance(rng, upgrade))) {
                    c.omenBonus = true;
                    c.announceIn = 1 + rng.nextInt(remaining);
                }
            }
            c.omenRemaining = remaining;
            if (remaining == 0 && !c.omenBonus) {
                c.phase = "NORMAL";
                c.omenKind = "";
            }
            c.freeReplay = outcome.replay();
            return new Step(bet, outcome.payout(), false, null, false);
        }
        if ("WEAK".equals(c.pendingOmen) || "STRONG".equals(c.pendingOmen)) {
            String kind = c.pendingOmen;
            c.pendingOmen = "";
            return omenEntry(c, bet, kind, rng);
        }
        return switch (NoLcdOdds.drawNormalLever(rng, setting)) {
            case MIDDLE_CHERRY -> {
                var outcome = play(control, NoLcdControl.Context.normal(NoLcdRole.MIDDLE_CHERRY), skillPercent, rng);
                c.phase = "AT_BLUE";
                c.atRemaining = NoLcdOdds.BLUE_SET_GAMES;
                c.blueSets = 1;
                c.setEntry = "BLUE7";
                yield new Step(bet, outcome.payout(), false, "BIG", false);
            }
            case NAZO_WEAK -> omenEntry(c, bet, "WEAK", rng);
            case NAZO_STRONG -> omenEntry(c, bet, "STRONG", rng);
            case ROLE -> {
                NoLcdRole role = NoLcdOdds.drawNormalRole(rng);
                if (role.rare()) {
                    var trigger = NoLcdOdds.drawRareTrigger(rng, setting);
                    if (trigger != NoLcdOdds.PendingOmen.NONE) c.pendingOmen = trigger.name();
                }
                var outcome = play(control, NoLcdControl.Context.normal(role), skillPercent, rng);
                c.freeReplay = outcome.replay();
                yield new Step(bet, outcome.payout(), false, null, false);
            }
        };
    }

    private static Step omenEntry(Cursor c, int bet, String kind, SplittableRandom rng) {
        boolean strong = "STRONG".equals(kind);
        c.phase = "OMEN";
        c.omenKind = kind;
        c.omenRemaining = NoLcdOdds.OMEN_GAMES;
        c.omenRare = 0;
        c.omenBonus = NoLcdOdds.chance(rng, strong ? NoLcdOdds.STRONG_DEFAULT_WIN : NoLcdOdds.WEAK_DEFAULT_WIN);
        c.announceIn = c.omenBonus ? 1 + rng.nextInt(NoLcdOdds.OMEN_GAMES) : 0;
        return new Step(bet, 0, false, null, false);
    }

    private static Step announce(Cursor c, int bet) {
        c.phase = "AT_RED";
        c.atRemaining = NoLcdOdds.RED_SET_GAMES;
        c.omenKind = "";
        c.setEntry = "";
        return new Step(bet, 0, false, "REG", false);
    }

    private static Step stepAt(Cursor c, int setting, SplittableRandom rng) {
        int bet = NoLcdOdds.BET;
        switch (c.phase) {
            case "AT_JUDGE" -> {
                boolean hit = NoLcdOdds.chance(rng, NoLcdOdds.judgeHitRate(setting));
                c.judgeHit = c.judgeHit || hit;
                int remaining = c.atRemaining - 1;
                if (remaining > 0) {
                    c.atRemaining = remaining;
                    return new Step(bet, NoLcdOdds.JUDGE_PAYOUT, true, null, false);
                }
                if (c.judgeHit) {
                    String type;
                    if (NoLcdOdds.chance(rng, NoLcdOdds.blueTransitionRate(setting))) {
                        c.phase = "AT_BLUE";
                        c.atRemaining = NoLcdOdds.BLUE_SET_GAMES;
                        c.blueSets = 1;
                        c.setEntry = "BLUE7";
                        type = "BIG";
                    } else {
                        c.phase = "AT_RED";
                        c.atRemaining = NoLcdOdds.RED_SET_GAMES;
                        c.setEntry = "RED7";
                        type = "REG";
                    }
                    c.judgeHit = false;
                    return new Step(bet, NoLcdOdds.JUDGE_PAYOUT, true, type, false);
                }
                c.phase = "NORMAL";
                c.judgeHit = false;
                return new Step(bet, NoLcdOdds.JUDGE_PAYOUT, true, null, true);
            }
            case "AT_BLUE" -> {
                int sets = c.blueSets;
                String started = null;
                if ("BLUE7".equals(c.setEntry)) c.setEntry = "";
                else if (NoLcdOdds.chance(rng, NoLcdOdds.BLUE_STOCK_RATE)) { sets++; started = "BIG"; }
                int remaining = c.atRemaining - 1;
                if (remaining <= 0) {
                    sets--;
                    if (sets > 0) {
                        c.atRemaining = NoLcdOdds.BLUE_SET_GAMES;
                        c.blueSets = sets;
                    } else {
                        c.blueSets = 0;
                        toJudge(c);
                    }
                } else {
                    c.atRemaining = remaining;
                    c.blueSets = sets;
                }
                return new Step(bet, NoLcdOdds.SET_PAYOUT, true, started, false);
            }
            default -> { // AT_RED
                c.setEntry = "";
                int remaining = c.atRemaining - 1;
                if (remaining <= 0) toJudge(c);
                else c.atRemaining = remaining;
                return new Step(bet, NoLcdOdds.SET_PAYOUT, true, null, false);
            }
        }
    }

    private static void toJudge(Cursor c) {
        c.phase = "AT_JUDGE";
        c.atRemaining = NoLcdOdds.JUDGE_GAMES;
        c.judgeHit = false;
    }

    private static NoLcdControl.Outcome play(NoLcdControl control, NoLcdControl.Context context,
                                             int skillPercent, SplittableRandom rng) {
        Plan plan = skilledThisGame(skillPercent, rng) ? bestPlan(control, context) : null;
        var history = SkillStopHistory.empty();
        for (Reel reel : Reel.values()) {
            int press = plan == null ? rng.nextInt(21) : press(plan, reel);
            var choice = control.choose(context, history, reel, press);
            history = history.append(reel, press, choice.stopIndex());
        }
        return control.outcome(context, history);
    }

    private static boolean skilledThisGame(int skillPercent, RandomGenerator random) {
        return skillPercent >= 100 || skillPercent > 0 && random.nextInt(100) < skillPercent;
    }

    private static int press(Plan plan, Reel reel) {
        return switch (reel) { case LEFT -> plan.left(); case CENTER -> plan.center(); case RIGHT -> plan.right(); };
    }

    private static Plan bestPlan(NoLcdControl control, NoLcdControl.Context context) {
        synchronized (BEST_PLANS) {
            Plan cached = BEST_PLANS.get(context);
            if (cached != null) return cached;
            Plan best = null;
            long bestScore = Long.MIN_VALUE;
            for (int l = 0; l < 21; l++) for (int c = 0; c < 21; c++) for (int r = 0; r < 21; r++) {
                int[] presses = {l, c, r};
                var history = SkillStopHistory.empty();
                for (Reel reel : Reel.values()) {
                    int p = presses[reel.ordinal()];
                    var choice = control.choose(context, history, reel, p);
                    history = history.append(reel, p, choice.stopIndex());
                }
                var outcome = control.outcome(context, history);
                long score = (long) outcome.payout() * 1000L + (outcome.replay() ? 500L : 0L);
                if (score > bestScore) {
                    bestScore = score;
                    best = new Plan(l, c, r);
                }
            }
            BEST_PLANS.put(context, best);
            return best;
        }
    }

    private static String cursorKey(String period, int machineId) { return "SIM_CURSOR:" + period + ":" + machineId; }

    private static String metadata(Connection db, String key) throws Exception {
        var rows = query(db, "SELECT value FROM metadata WHERE key=?", key);
        return rows.isEmpty() ? null : (String) rows.getFirst().get("value");
    }

    private static void putMetadata(Connection db, String key, String value) throws Exception {
        execute(db, "INSERT INTO metadata(key,value) VALUES(?,?) ON CONFLICT(key) DO UPDATE SET value=excluded.value", key, value);
    }

    private static int execute(Connection db, String sql, Object... values) throws Exception {
        try (var ps = db.prepareStatement(sql)) {
            for (int i = 0; i < values.length; i++) ps.setObject(i + 1, values[i]);
            return ps.executeUpdate();
        }
    }

    private static java.util.List<Map<String, Object>> query(Connection db, String sql, Object... values) throws Exception {
        try (var ps = db.prepareStatement(sql)) {
            for (int i = 0; i < values.length; i++) ps.setObject(i + 1, values[i]);
            try (var rs = ps.executeQuery()) {
                var out = new java.util.ArrayList<Map<String, Object>>();
                while (rs.next()) {
                    Map<String, Object> row = new LinkedHashMap<>();
                    for (int i = 1; i <= rs.getMetaData().getColumnCount(); i++)
                        row.put(rs.getMetaData().getColumnLabel(i), rs.getObject(i));
                    out.add(row);
                }
                return out;
            }
        }
    }

    private static long n(Map<String, Object> row, String key) { return ((Number) row.get(key)).longValue(); }

    private NoLcdMachineDataSimulator() {}
}
