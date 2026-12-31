package jp.pirijuggler.paper.data;

import com.google.gson.JsonParser;
import jp.pirijuggler.paper.config.ConfigValidation;
import jp.pirijuggler.paper.database.PiriDatabase;
import jp.pirijuggler.paper.machine.Machine;
import jp.pirijuggler.paper.machine.MachineType;
import org.junit.jupiter.api.*;
import org.junit.jupiter.api.io.TempDir;
import java.nio.file.*;
import java.util.*;
import static org.junit.jupiter.api.Assertions.*;

class NoLcdMachineDataSimulatorTest {
    @TempDir Path directory;
    PiriDatabase db;
    String period;
    int machineId;
    static final long NOW = 1_700_000_000_000L;

    @BeforeEach void open() throws Exception {
        var path = Path.of(System.getProperty("piri.specRoot"), "paper/src/main/resources/config.yml");
        Map<String, Object> config;
        try (var reader = Files.newBufferedReader(path)) { config = ConfigValidation.load(reader).values(); }
        db = new PiriDatabase(directory.resolve("piri.db"));
        db.open(1, NOW, config, new SplittableRandom(1), ignored -> {});
        machineId = db.create(new Machine.Location(UUID.randomUUID(), "world", 0, 64, 0, "NORTH"),
                MachineType.NO_LCD, NOW);
        period = db.state().period();
    }

    @AfterEach void close() throws Exception { db.close(); }

    private String cursor() throws Exception {
        return (String) db.rows("SELECT value FROM metadata WHERE key=?",
                "SIM_CURSOR:" + period + ":" + machineId).getFirst().get("value");
    }

    @Test void skillPercentBoundsAreValidated() {
        assertThrows(IllegalArgumentException.class, () -> NoLcdMachineDataSimulator.run(
                directory.resolve("piri.db"), machineId, 1, 1, period, new SplittableRandom(1), NOW + 1, -1));
        assertThrows(IllegalArgumentException.class, () -> NoLcdMachineDataSimulator.run(
                directory.resolve("piri.db"), machineId, 1, 1, period, new SplittableRandom(1), NOW + 1, 101));
    }

    @Test void omenAndAtContinuationSurviveSeparateCommands() throws Exception {
        db.sql("INSERT INTO metadata(key,value) VALUES(?,?)",
                "SIM_CURSOR:" + period + ":" + machineId,
                "{\"kind\":\"NO_LCD\",\"phase\":\"OMEN\",\"omenKind\":\"WEAK\",\"omenRemaining\":2,"
                        + "\"omenBonus\":true,\"announceIn\":5}");
        var first = NoLcdMachineDataSimulator.run(directory.resolve("piri.db"),
                machineId, 1, 1, period, new SplittableRandom(1), NOW + 10);
        assertEquals(1, first.games());
        var afterFirst = JsonParser.parseString(cursor()).getAsJsonObject();
        assertEquals("OMEN", afterFirst.get("phase").getAsString());
        assertEquals(1, afterFirst.get("omenRemaining").getAsInt());
        // Final omen game with the bonus held becomes the announcement.
        var second = NoLcdMachineDataSimulator.run(directory.resolve("piri.db"),
                machineId, 1, 1, period, new SplittableRandom(2), NOW + 20);
        assertEquals(0, second.big(), "red-7 announcement is not BIG");
        assertEquals(1, second.reg(), "red-7 announcement counts REG");
        var afterSecond = JsonParser.parseString(cursor()).getAsJsonObject();
        assertEquals("AT_RED", afterSecond.get("phase").getAsString());
        assertEquals(15, afterSecond.get("atRemaining").getAsInt());
        var history = db.rows("SELECT bonus_type,games FROM bonus_history WHERE machine_id=? ORDER BY id",
                machineId);
        assertEquals(1, history.size());
        assertEquals("REG", history.getFirst().get("bonus_type"));
        // AT games continue across commands without counting as normal games.
        var third = NoLcdMachineDataSimulator.run(directory.resolve("piri.db"),
                machineId, 1, 3, period, new SplittableRandom(3), NOW + 30);
        assertEquals(3, third.games());
        assertEquals(12, JsonParser.parseString(cursor()).getAsJsonObject()
                .get("atRemaining").getAsInt());
    }


    /**
     * Statistics判定 mirrors NoLcdGame: judge continuation red = REG,
     * blue entry = BIG, each stock drawn in a blue set = BIG, and ordinary
     * set games count nothing.
     */
    @Test void stepCountsRegPerRedSetAndBigPerBlueStock() {
        var control = new jp.pirijuggler.common.reel.NoLcdControl();
        // Judge success: exactly one counted set matching the granted phase.
        boolean sawRed = false, sawBlue = false;
        var rng = new java.util.SplittableRandom(7);
        for (int i = 0; i < 400 && !(sawRed && sawBlue); i++) {
            var c = new NoLcdMachineDataSimulator.Cursor();
            c.phase = "AT_JUDGE";
            c.atRemaining = 1;
            c.judgeHit = true;
            var step = NoLcdMachineDataSimulator.step(c, control, 6, 80, rng);
            String expected = c.phase.equals("AT_BLUE") ? "BIG" : "REG";
            assertEquals(expected, step.bonusStarted(), "phase " + c.phase);
            sawRed |= expected.equals("REG");
            sawBlue |= expected.equals("BIG");
        }
        assertTrue(sawRed && sawBlue, "both continuation outcomes must occur");

        // Blue set: stock draws count BIG each, ordinary games count null,
        // and consuming the stocked set at the boundary recounts nothing.
        int stocks = 0;
        for (int i = 0; i < 600 && stocks < 3; i++) {
            var c = new NoLcdMachineDataSimulator.Cursor();
            c.phase = "AT_BLUE";
            c.atRemaining = 30;
            c.blueSets = 1;
            var step = NoLcdMachineDataSimulator.step(c, control, 6, 80, rng);
            if (c.blueSets == 2) {
                stocks++;
                assertEquals("BIG", step.bonusStarted(), "stock acquisition is one BIG");
            } else {
                assertNull(step.bonusStarted(), "ordinary blue game counts nothing");
            }
        }
        assertEquals(3, stocks, "stock draws must occur");
        var boundary = new NoLcdMachineDataSimulator.Cursor();
        boundary.phase = "AT_BLUE";
        boundary.atRemaining = 1;
        boundary.blueSets = 2;
        boundary.setEntry = "BLUE7";
        var step = NoLcdMachineDataSimulator.step(boundary, control, 6, 80, rng);
        assertNull(step.bonusStarted(), "consuming a stocked set does not recount it");
        assertEquals(1, boundary.blueSets);
        assertEquals(30, boundary.atRemaining);
    }

    @Test void runHistoryUsesSame判定AndZeroGamesInAt() throws Exception {
        db.sql("INSERT INTO metadata(key,value) VALUES(?,?)",
                "SIM_CURSOR:" + period + ":" + machineId,
                "{\"kind\":\"NO_LCD\",\"phase\":\"AT_JUDGE\",\"atRemaining\":1,\"judgeHit\":true}");
        var result = NoLcdMachineDataSimulator.run(directory.resolve("piri.db"),
                machineId, 6, 1, period, new SplittableRandom(3), NOW + 10);
        assertEquals(1, result.big() + result.reg(), "one counted set");
        var history = db.rows("SELECT bonus_type,games FROM bonus_history WHERE machine_id=? ORDER BY id",
                machineId);
        assertEquals(1, history.size());
        assertEquals(result.big() == 1 ? "BIG" : "REG", history.getFirst().get("bonus_type"));
        assertEquals(0L, ((Number) history.getFirst().get("games")).longValue(),
                "in-AT count has zero normal games since the previous bonus");
        var stats = db.rows("SELECT big_count,reg_count,last_bonus_type FROM machine_period_stats"
                + " WHERE machine_id=? AND business_period_id=?", machineId, period).getFirst();
        assertEquals(result.big(), ((Number) stats.get("big_count")).longValue());
        assertEquals(result.reg(), ((Number) stats.get("reg_count")).longValue());
        assertEquals(history.getFirst().get("bonus_type"), stats.get("last_bonus_type"));
    }

    @Test void payoutStaysNearAgreedTableAtDefaultSkill() {
        // Default skill premise (80% follow plan, as SKILL_STOP): the
        // simulated payout must not drift far from the agreed table
        // (setting 1 = 98.0%). Blue-set tail variance is large, so the
        // band is wide; this guards against structural drift, not noise.
        long[] r = NoLcdMachineDataSimulator.simulate(1, 400_000, 80, 12346L);
        double payout = 100.0 * r[1] / r[0];
        assertTrue(payout > 88.0 && payout < 108.0, "payout " + payout);
        // Counted判定 events: every red set REG, every blue stock BIG.
        assertTrue(r[2] > 300, "REG starts " + r[2]);
        assertTrue(r[3] > 100, "BIG starts " + r[3]);
    }
}
