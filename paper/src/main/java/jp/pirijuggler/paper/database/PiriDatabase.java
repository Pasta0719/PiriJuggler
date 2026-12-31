package jp.pirijuggler.paper.database;

import com.google.gson.JsonArray;
import com.google.gson.JsonObject;
import jp.pirijuggler.paper.machine.DomainException;
import jp.pirijuggler.paper.machine.Machine;
import jp.pirijuggler.paper.machine.MachineType;
import jp.pirijuggler.paper.game.god.GodMachineRuntime;
import jp.pirijuggler.paper.game.JugglerGodRuntime;
import jp.pirijuggler.paper.game.JugglerGodSettingHint;
import jp.pirijuggler.paper.game.pachinko.PachinkoRuntime;
import jp.pirijuggler.paper.reel.StopCatalogue;
import jp.pirijuggler.paper.reel.StopSolver;
import jp.pirijuggler.paper.session.Session;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.sql.*;
import java.time.Instant;
import java.time.ZoneId;
import java.util.*;
import java.util.function.Consumer;
import java.util.random.RandomGenerator;

/** Connection, queries and transactions are confined to one dedicated DB thread. */
public final class PiriDatabase implements AutoCloseable {
    public record State(String period, String profile, List<Machine> machines, List<Session> sessions) {
        public Machine machine(int id) { return machines.stream().filter(m -> m.id() == id && !m.deleted()).findFirst().orElse(null); }
        public Session session(UUID player) { return sessions.stream().filter(s -> s.player().equals(player)).findFirst().orElse(null); }
        public boolean busy(int id) { return sessions.stream().anyMatch(s -> s.machine() == id && s.ownsLock()); }
    }
    @FunctionalInterface public interface Transaction<T> { T run() throws Exception; }
    private final Path file;
    private final Thread owner;
    private Connection connection;
    private String period;
    private String profile;
    private Map<String,Object> recoveryConfig;
    private StopSolver recoverySolver;
    public PiriDatabase(Path file) { this.file = file; owner = Thread.currentThread(); }
    private void checkThread() { if (Thread.currentThread() != owner) throw new IllegalStateException("DB thread required"); }
    public State open(long jvmStart, long now, Map<String, Object> config, RandomGenerator eventRng, Consumer<String> warning) throws Exception {
        checkThread(); Files.createDirectories(file.toAbsolutePath().getParent());
        recoveryConfig=config; recoverySolver=new StopSolver(new StopCatalogue());
        Class.forName("org.sqlite.JDBC");
        connection = DriverManager.getConnection("jdbc:sqlite:" + file.toAbsolutePath());
        try {
            sql("PRAGMA journal_mode=WAL"); sql("PRAGMA foreign_keys=ON"); sql("PRAGMA synchronous=FULL"); sql("PRAGMA busy_timeout=5000");
            boolean exists = !rows("SELECT name FROM sqlite_master WHERE type='table' AND name NOT LIKE 'sqlite_%'").isEmpty();
            if (exists && (!tableExists("metadata") || !"4".equals(metadata("schema_version"))))
                throw new SQLException("schema_version != 4: back up piri.db, then remove the old development DB before restarting. No data was deleted.");
            transaction(() -> {
                if (!exists) {
                    try (var input = PiriDatabase.class.getResourceAsStream("/schema-v4.sql")) {
                        if (input == null) throw new SQLException("Missing schema-v4.sql");
                        for (String statement : new String(input.readAllBytes(), StandardCharsets.UTF_8).split(";"))
                            if (!statement.isBlank()) sql(statement);
                    }
                    metadata("schema_version", "4");
                }
                ensureMachineTypeColumn();
                ensureMachineRuntimeColumn();
                ensureMachineStateColumn();
                ensureJugglerGodHistoryTable();
                ensureMobilePairingTable();
                String oldJvm = metadata("current_jvm_start_ms");
                if (Long.toString(jvmStart).equals(oldJvm)) {
                    period = Objects.requireNonNull(metadata("current_business_period_id"));
                    profile = (String) one("SELECT profile_name FROM business_periods WHERE business_period_id=?", period).get("profile_name");
                } else {
                    RecoveryStore recovery=recovery();
                    for (Session session : sessions()) if (session.ownsLock()) {
                        if(!session.ready()&&!preserveSkill(session)) recovery.settle(session,now);
                    }
                    // Apply the same entitlement-aware predicate during restart, idle,
                    // expiry and reseat. A 32G comeback has game_state=SEATED_READY
                    // between spins but is still an unresolved machine entitlement.
                    for (Session owned : sessions()) if (owned.ownsLock()) {
                        if (preserveSkill(owned))
                            sql("UPDATE player_sessions SET lifecycle='SUSPENDED_GRACE',lock_expires_at=? WHERE session_id=?",
                                    Long.MAX_VALUE,owned.id().toString());
                        else
                            sql("UPDATE player_sessions SET lifecycle='SUSPENDED_SAFE',lock_expires_at=NULL WHERE session_id=?",
                                    owned.id().toString());
                    }
                    // A true JVM restart ends only ordinary HIGH/ULTRA anticipation and
                    // small-role streaks. Preserve HEAVEN, GOD_CHAIN, confirmed stocks,
                    // saved bonuses and coin balances. Recovery settlement above runs first.
                    for(Machine m:machines()) if(!m.deleted() &&
                            (m.type()==MachineType.JUGGLER_GOD||m.type()==MachineType.JUGGLER_GOD_EXTREME)){
                        String normalized=JugglerGodRuntime.fromJson(m.runtimeJson())
                                .resetNewSessionPrecursors().toJsonString();
                        sql("UPDATE machines SET machine_runtime_json=?,updated_at=? WHERE machine_id=?",
                                normalized,now,m.id());
                        sql("UPDATE player_sessions SET machine_state_json=? WHERE machine_id=? AND lifecycle='SUSPENDED_SAFE'",
                                normalized,m.id());
                    }
                    var day = Instant.ofEpochMilli(now).atZone(ZoneId.of("Asia/Tokyo")).toLocalDate();
                    var resolved = StartupProfile.resolve(config, day, metadata("next_start_profile"));
                    period = UUID.randomUUID().toString(); profile = resolved.name();
                    sql("INSERT INTO business_periods VALUES(?,?,?,?,?,?)", period, day.toString(), now, jvmStart, profile, resolved.source());
                    List<Machine> machines = machines();
                    for (Machine machine : machines) if (!machine.deleted()) initializeStats(machine.id(), now);
                    for (var allocation : resolved.allocate(machines, eventRng, warning).entrySet()) {
                        int id = allocation.getKey(), setting = allocation.getValue();
                        int old = machines.stream().filter(m -> m.id() == id).findFirst().orElseThrow().setting();
                        sql("UPDATE machines SET setting=?,updated_at=? WHERE machine_id=?", setting, now, id);
                        sql("INSERT INTO setting_history(machine_id,business_period_id,changed_at,old_setting,new_setting,reason,profile_name) VALUES(?,?,?,?,?,?,?)",
                                id, period, now, old, setting, resolved.reason(), profile);
                    }
                    metadata("current_jvm_start_ms", Long.toString(jvmStart)); metadata("current_business_period_id", period);
                    sql("DELETE FROM metadata WHERE key LIKE 'SIM_CURSOR:%'");
                    sql("DELETE FROM metadata WHERE key='next_start_profile'");
                }
                return null;
            });
            return state();
        } catch (Exception error) { connection.close(); connection = null; throw error; }
    }
    public <T> T transaction(Transaction<T> operation) throws Exception {
        checkThread(); connection.setAutoCommit(false);
        try { T result = operation.run(); connection.commit(); return result; }
        catch (Exception error) { connection.rollback(); throw error; }
        finally { connection.setAutoCommit(true); }
    }
    public State state() throws SQLException { return new State(period, profile, List.copyOf(machines()), List.copyOf(sessions())); }
    public int create(Machine.Location location, long now) throws Exception {
        return create(location, MachineType.JUGGLER, now);
    }
    public int create(Machine.Location location, MachineType type, long now) throws Exception {
        Objects.requireNonNull(type);
        return transaction(() -> {
            rejectDuplicate(location, 0);
            int id = ((Number) one("SELECT COALESCE(MAX(machine_id),0)+1 AS next FROM machines").get("next")).intValue();
            sql("INSERT INTO machines(machine_id,world_uuid,world_name,x,y,z,facing,machine_type,setting,created_at,updated_at) VALUES(?,?,?,?,?,?,?, ?,1,?,?)",
                    id, location.world().toString(), location.worldName(), location.x(), location.y(), location.z(), location.facing(), type.name(), now, now);
            initializeStats(id, now); return id;
        });
    }
    public void setMachineType(int id, MachineType type, long now) throws Exception {
        Objects.requireNonNull(type);
        transaction(() -> {
            Machine machine = requireMachine(id); requireFree(id);
            if (machine.type() != type) requireNoEntitlement(id, machine.type());
            sql("UPDATE machines SET machine_type=?,updated_at=? WHERE machine_id=?", type.name(), now, id);
            sql("DELETE FROM metadata WHERE key=?", "SIM_CURSOR:"+period+":"+id);
            if (machine.type() != type) {
                // machine_state_json is machine-family-local state (e.g. the
                // HYPER_DOG "hyperDog" snapshot). Carrying it across a type
                // change makes the next family's transitions look like a
                // HYPER_DOG transition to the persistence guard and every
                // save is rejected (HYPER_DOG_STATE_MISMATCH). Reset the
                // suspended session's machine-local fields; credit and held
                // medals are the player's wallet and stay untouched.
                // requireFree above guarantees no ACTIVE/GRACE session, so
                // no protected entitlement (omen, AT, comeback) is dropped.
                sql("UPDATE player_sessions SET machine_state_json=NULL,game_state='SEATED_READY',"
                        + "current_bet=0,bonus_type=NULL,bonus_payout_count=0,lamp_on=0,"
                        + "notice_state='NONE',spin_id=NULL,internal_role=NULL,premium_type=NULL,"
                        + "motion_profile=NULL,stopped_mask=0 WHERE machine_id=?", id);
            }
            return null;
        });
    }

    /**
     * Keep only the state keys belonging to the machine family being seated.
     * Sessions seated before a type change (or by an older build) can still
     * carry another family's keys; inheriting them verbatim re-creates the
     * HYPER_DOG_STATE_MISMATCH persistence failure on the first save.
     */
    static String inheritedState(MachineType type, String text) {
        if (text == null || text.isBlank()) return null;
        JsonObject state;
        try { state = com.google.gson.JsonParser.parseString(text).getAsJsonObject(); }
        catch (RuntimeException invalid) { return null; }
        JsonObject kept = new JsonObject();
        for (var entry : state.entrySet()) {
            String key = entry.getKey();
            boolean own = switch (type) {
                case NO_LCD -> key.startsWith("noLcd");
                case SKILL_STOP -> key.startsWith("skill");
                case HYPER_DOG -> key.equals("hyperDog") || key.equals("reel");
                default -> false;
            };
            if (own) kept.add(key, entry.getValue());
        }
        if (type == MachineType.HYPER_DOG && !kept.has("hyperDog")) return null;
        return kept.size() == 0 ? null : kept.toString();
    }
    public void redefine(int id, Machine.Location location, long now) throws Exception {
        transaction(() -> {
            Machine machine = requireMachine(id); requireFree(id); rejectDuplicate(location, id);
            if (machine.location().sameBlock(location)) sql("UPDATE machines SET updated_at=? WHERE machine_id=?", now, id);
            else sql("UPDATE machines SET world_uuid=?,world_name=?,x=?,y=?,z=?,facing=?,updated_at=? WHERE machine_id=?",
                    location.world().toString(), location.worldName(), location.x(), location.y(), location.z(), location.facing(), now, id);
            return null;
        });
    }
    public void remove(int id, long now) throws Exception {
        transaction(() -> {
            Machine machine = requireMachine(id); requireFree(id);
            requireNoEntitlement(id, machine.type());
            sql("UPDATE machines SET deleted=1,enabled=0,updated_at=? WHERE machine_id=?", now, id);
            sql("DELETE FROM metadata WHERE key=?", "SIM_CURSOR:"+period+":"+id);
            return null;
        });
    }
    public Session seat(UUID player, int id, long now) throws Exception {
        return transaction(() -> {
            Machine machine = requireMachine(id);
            if (!machine.enabled()) throw new DomainException("MACHINE_DISABLED");
            Session existing = session(player);
            if (existing != null && existing.machine() != id) throw new DomainException("RECOVERY_REQUIRED");
            if (!rows("SELECT session_id FROM player_sessions WHERE machine_id=? AND lifecycle IN ('ACTIVE','SUSPENDED_GRACE') AND player_uuid<>?", id, player.toString()).isEmpty())
                throw new DomainException("MACHINE_OCCUPIED");

            // Real play supersedes any synthetic /piri sim continuation cursor.
            // Otherwise a later simulation could resurrect a bonus that existed before
            // the player actually used the machine.
            sql("DELETE FROM metadata WHERE key=?", "SIM_CURSOR:"+period+":"+id);

            if (existing != null && existing.lifecycle() == Session.Lifecycle.SUSPENDED_GRACE && existing.number("lock_expires_at") <= now) {
                if(preserveSkill(existing))sql("UPDATE player_sessions SET lock_expires_at=? WHERE player_uuid=?",Long.MAX_VALUE,player.toString());
                else if(!existing.ready()) recovery().settle(existing,now);
                if(!preserveSkill(existing))sql("UPDATE player_sessions SET lifecycle='SUSPENDED_SAFE',lock_expires_at=NULL WHERE player_uuid=?", player.toString());
                existing = session(player);
            }
            if (existing != null && existing.lifecycle() == Session.Lifecycle.SUSPENDED_SAFE)
                sql("UPDATE player_sessions SET source_business_period_id=? WHERE player_uuid=?", period, player.toString());

            // Recovery may have changed machine_runtime_json. Always reload after recovery.
            machine=requireMachine(id);
            String machineState=switch(machine.type()){
                case GOD -> GodMachineRuntime.fromJson(machine.runtimeJson()).gameplay().toJsonString();
                case JUGGLER_GOD, JUGGLER_GOD_EXTREME -> JugglerGodSettingHint.preserve(machine.runtimeJson(),JugglerGodRuntime.fromJson(machine.runtimeJson()).toJson());
                case SKILL_STOP, NO_LCD, HYPER_DOG -> existing!=null&&existing.machine()==id
                        ?inheritedState(machine.type(),existing.text("machine_state_json")):null;
                case PACHINKO -> existing!=null&&existing.machine()==id
                        ? PachinkoRuntime.fromJson(existing.text("machine_state_json")).toJsonString()
                        : PachinkoRuntime.fromJson(machine.runtimeJson()).toJsonString();
                default -> null;
            };

            if (existing == null) {
                sql("INSERT INTO player_sessions(session_id,player_uuid,machine_id,source_business_period_id,game_state,lifecycle,credit,held_medals,display_left_stop,display_center_stop,display_right_stop,machine_state_json,last_activity) VALUES(?,?,?,?,'SEATED_READY','ACTIVE',0,0,?,?,?,?,?)",
                        UUID.randomUUID().toString(), player.toString(), id, period, machine.left(), machine.center(), machine.right(), machineState, now);
            } else {
                sql("UPDATE player_sessions SET lifecycle='ACTIVE',lock_expires_at=NULL,machine_state_json=?,last_activity=? WHERE player_uuid=?", machineState, now, player.toString());
            }

            // A forced recovery completes the bonus that was in progress, but confirmed
            // JUGGLER_GOD stock must remain playable. Resume one stock immediately as the
            // same 0G BONUS_PENDING path used during uninterrupted play. bonusOrigin/mode
            // are deliberately preserved so the final stock still reaches the correct
            // GOD-end heaven or HEAVEN 50% continuation transition.
            if(machine.type()==MachineType.JUGGLER_GOD||machine.type()==MachineType.JUGGLER_GOD_EXTREME){
                JugglerGodRuntime runtime=JugglerGodRuntime.fromJson(machine.runtimeJson());
                if(runtime.stockLampOn()){
                    boolean preferReg="RECOVERY_STOCK_PRIORITY_REG".equals(runtime.lastEvent())&&runtime.additionalRegStock()>0;
                    boolean big=!preferReg&&runtime.additionalBigStock()>0;
                    int nextBig=runtime.additionalBigStock()-(big?1:0);
                    int nextReg=runtime.additionalRegStock()-(big?0:1);
                    String type=big?"BIG":"REG";
                    JugglerGodRuntime release=runtime.release(nextBig,nextReg,"RECOVERY_STOCK_RELEASE_"+type);
                    machineState=JugglerGodSettingHint.preserve(machine.runtimeJson(),release.toJson());
                    sql("UPDATE machines SET machine_runtime_json=?,updated_at=? WHERE machine_id=?",machineState,now,id);
                    sql("UPDATE player_sessions SET game_state=?,current_bet=0,bonus_type=?,bonus_payout_count=0,lamp_on=0,notice_state='NONE',machine_state_json=?,last_activity=? WHERE player_uuid=?",
                            "BONUS_PENDING_"+type,type,machineState,now,player.toString());
                }
            }
            return session(player);
        });
    }

    public String closeSession(UUID player, UUID sessionId, int machine, long sequence, long now, long graceMs) throws Exception {
        return closeSession(player,sessionId,machine,sequence,now,graceMs,null);
    }
    public String closeSession(UUID player, UUID sessionId, int machine, long sequence, long now, long graceMs, Session motion) throws Exception {
        return transaction(() -> {
            Session session = session(player);
            if (session == null || !session.id().equals(sessionId) || session.machine() != machine || session.lifecycle() != Session.Lifecycle.ACTIVE)
                throw new DomainException("SESSION_MISMATCH");
            if (sequence <= session.sequence()) throw new DomainException("SEQUENCE_OLD");
            if(motion!=null)new GameStore(this).saveMotion(motion);
            boolean cashout = !rows("SELECT transaction_id FROM cashout_transactions WHERE player_uuid=? AND status<>'COMPLETED'", player.toString()).isEmpty();
            // SEATED_READY may still own a 32 paid-game HYPER_DOG comeback.
            // Explicit CLOSE must not release the machine or delete the player
            // snapshot while that reward is pending. Legacy types are unchanged.
            boolean protectedComeback=session.ready() &&
                    (requireMachine(machine).type()==MachineType.HYPER_DOG
                            ||requireMachine(machine).type()==MachineType.NO_LCD) &&
                    preserveSkill(session);
            if (session.ready() && !protectedComeback &&
                    session.number("credit") == 0 && session.number("held_medals") == 0 && !cashout) {
                sql("DELETE FROM player_sessions WHERE player_uuid=?", player.toString()); return "SESSION_END";
            }
            boolean closeSafe=session.ready()&&!protectedComeback;
            String lifecycle=closeSafe?"SUSPENDED_SAFE":"SUSPENDED_GRACE";
            Long expires=closeSafe?null:protectedComeback?Long.MAX_VALUE:Math.addExact(now,graceMs);
            sql("UPDATE player_sessions SET lifecycle=?,lock_expires_at=?,last_activity=?,last_client_sequence=? WHERE player_uuid=?",
                    lifecycle, expires, now, sequence, player.toString());
            return closeSafe?"USER_CLOSE_SAFE":"USER_CLOSE_GRACE";
        });
    }
    public void disconnect(UUID player, long now, long graceMs) throws Exception {
        disconnect(player,now,graceMs,null);
    }
    public void disconnect(UUID player,long now,long graceMs,Session motion) throws Exception {
        transaction(() -> { if(motion!=null)new GameStore(this).saveMotion(motion); sql("UPDATE player_sessions SET lifecycle='SUSPENDED_GRACE',lock_expires_at=?,last_activity=? WHERE player_uuid=? AND lifecycle='ACTIVE'",
                now + graceMs, now, player.toString()); return null; });
    }
    /**
     * An OP explicitly requested a historical simulation on this cabinet, or the
     * current owner is already disconnected/suspended. Settle unresolved spins
     * using the ordinary audited recovery path, then safely release only this
     * cabinet's lock. Wallet/credit/held medals remain in player_sessions for
     * the existing /piri recover cashout flow. No player session is deleted.
     */
    public List<UUID> releaseMachineForSimulation(int machineId,long now) throws Exception {
        return transaction(() -> {
            requireMachine(machineId);
            RecoveryStore recovery=recovery();
            List<UUID> affected=new ArrayList<>();
            for(Session session:sessions()){
                if(session.machine()!=machineId||!session.ownsLock())continue;
                // An unfinished HYPER_DOG game or comeback is a financial right.
                // No administrative simulator path may silently release its lock.
                MachineType machineType=requireMachine(machineId).type();
                if((machineType==MachineType.HYPER_DOG||machineType==MachineType.NO_LCD) && preserveSkill(session))
                    throw new jp.pirijuggler.paper.machine.DomainException("RECOVERY_REQUIRED");
                if(!session.ready())recovery.settleRemoteLogin(session,now);
                sql("UPDATE player_sessions SET lifecycle='SUSPENDED_SAFE',lock_expires_at=NULL,last_activity=? WHERE session_id=?",
                        now,session.id().toString());
                affected.add(session.player());
            }
            return List.copyOf(affected);
        });
    }

    public void expire(long now) throws Exception {
        transaction(() -> {
            RecoveryStore recovery=recovery();
            for (Session session : sessions()) if (session.lifecycle() == Session.Lifecycle.SUSPENDED_GRACE && session.number("lock_expires_at") <= now) {
                if(preserveSkill(session)){sql("UPDATE player_sessions SET lock_expires_at=? WHERE session_id=?",Long.MAX_VALUE,session.id().toString());continue;}
                if(!session.ready()) recovery.settle(session,now);
                sql("UPDATE player_sessions SET lifecycle='SUSPENDED_SAFE',lock_expires_at=NULL WHERE session_id=?", session.id().toString());
            }
            return null;
        });
    }
    /** Force-settle both expired grace sessions and ACTIVE sessions that reached idle timeout. Returns players idled now. */
    public List<UUID> maintain(long now,long idleMs) throws Exception {
        if(idleMs<0)throw new IllegalArgumentException("idleMs");
        return transaction(() -> {
            RecoveryStore recovery=recovery();List<UUID> idled=new ArrayList<>();
            for(Session session:sessions()){
                boolean grace=session.lifecycle()==Session.Lifecycle.SUSPENDED_GRACE&&session.number("lock_expires_at")<=now;
                boolean idle=session.lifecycle()==Session.Lifecycle.ACTIVE&&now-session.number("last_activity")>=idleMs;
                if(!grace&&!idle)continue;
                if(preserveSkill(session)){sql("UPDATE player_sessions SET lifecycle='SUSPENDED_GRACE',lock_expires_at=?,last_activity=? WHERE session_id=?",Long.MAX_VALUE,now,session.id().toString());if(idle)idled.add(session.player());continue;}
                if(!session.ready())recovery.settle(session,now);
                sql("UPDATE player_sessions SET lifecycle='SUSPENDED_SAFE',lock_expires_at=NULL,last_activity=? WHERE session_id=?",now,session.id().toString());
                if(idle)idled.add(session.player());
            }
            return List.copyOf(idled);
        });
    }
    public JsonObject adminState(int id) throws SQLException {
        Machine machine = requireMachine(id); JsonObject json = new JsonObject();
        json.addProperty("machineId", id); json.addProperty("setting", machine.setting());
        json.addProperty("autoSetting", machine.autoSetting()); json.addProperty("enabled", machine.enabled());
        json.addProperty("activeProfile", profile); json.addProperty("busy", state().busy(id));
        Map<String, Object> stats = one("SELECT * FROM machine_period_stats WHERE machine_id=? AND business_period_id=?", id, period);
        String[] sql = {"total_games", "big_count", "reg_count", "current_games", "today_difference", "today_max_difference"};
        String[] wire = {"totalGames", "bigCount", "regCount", "currentGames", "todayDifference", "todayMaxDifference"};
        for (int i = 0; i < sql.length; i++) json.addProperty(wire[i], (Number) stats.get(sql[i]));
        JsonArray history = new JsonArray();
        for (var row : rows("SELECT * FROM setting_history WHERE machine_id=? ORDER BY changed_at DESC,id DESC LIMIT 30", id)) {
            JsonObject entry = new JsonObject();
            entry.addProperty("machineId", id); entry.addProperty("businessPeriodId", (String) row.get("business_period_id"));
            entry.addProperty("time", (Number) row.get("changed_at")); entry.addProperty("old", (Number) row.get("old_setting"));
            entry.addProperty("new", (Number) row.get("new_setting")); entry.addProperty("reason", (String) row.get("reason"));
            entry.addProperty("actorUuid", (String) row.get("actor_uuid")); entry.addProperty("profileName", (String) row.get("profile_name")); history.add(entry);
        }
        json.add("settingHistory", history); return json;
    }
    private void rejectDuplicate(Machine.Location location, int own) throws SQLException {
        if (!rows("SELECT machine_id FROM machines WHERE world_uuid=? AND x=? AND y=? AND z=? AND deleted=0 AND machine_id<>?",
                location.world().toString(), location.x(), location.y(), location.z(), own).isEmpty()) throw new DomainException("LOCATION_ALREADY_REGISTERED");
    }
    /**
     * A suspended session can still hold a machine-family entitlement
     * (NO_LCD omen/AT, HYPER_DOG comeback) between spins. Type change and
     * removal must not silently drop it; foreign stale keys left by an
     * older build do not count.
     */
    private void requireNoEntitlement(int id, MachineType type) throws SQLException {
        for (Session session : sessions()) {
            if (session.machine() != id) continue;
            // preserveSkill distinguishes a real entitlement (omen/AT,
            // comeback) from an idle snapshot that merely carries the key.
            boolean held = false;
            if (type == MachineType.NO_LCD || type == MachineType.HYPER_DOG) {
                try { held = preserveSkill(session); }
                catch (RuntimeException corrupt) { held = false; }
            }
            if (held) throw new DomainException("MACHINE_OCCUPIED");
        }
    }
    private void requireFree(int id) throws SQLException {
        if (!rows("SELECT session_id FROM player_sessions WHERE machine_id=? AND lifecycle IN ('ACTIVE','SUSPENDED_GRACE')", id).isEmpty()) throw new DomainException("MACHINE_OCCUPIED");
    }
    private Machine requireMachine(int id) throws SQLException {
        return machines().stream().filter(m -> m.id() == id && !m.deleted()).findFirst().orElseThrow(() -> new DomainException("INVALID_STATE"));
    }
    private void initializeStats(int id, long now) throws SQLException {
        sql("INSERT INTO machine_period_stats(machine_id,business_period_id) VALUES(?,?)", id, period);
        sql("INSERT INTO graph_points(machine_id,business_period_id,game,difference,occurred_at) VALUES(?,?,0,0,?)", id, period, now);
    }
    private Session session(UUID player) throws SQLException {
        var rows = rows("SELECT * FROM player_sessions WHERE player_uuid=?", player.toString()); return rows.isEmpty() ? null : new Session(rows.getFirst());
    }
    private List<Session> sessions() throws SQLException { return rows("SELECT * FROM player_sessions ORDER BY rowid").stream().map(Session::new).toList(); }
    private List<Machine> machines() throws SQLException {
        List<Machine> result = new ArrayList<>();
        for (var row : rows("SELECT * FROM machines ORDER BY machine_id")) {
            var location = new Machine.Location(UUID.fromString((String) row.get("world_uuid")), (String) row.get("world_name"), n(row,"x"), n(row,"y"), n(row,"z"), (String) row.get("facing"));
            MachineType type=MachineType.valueOf(Objects.toString(row.get("machine_type"),"JUGGLER"));
            result.add(new Machine(n(row,"machine_id"), location, type, n(row,"setting"), n(row,"enabled") != 0, n(row,"auto_setting") != 0,
                    n(row,"deleted") != 0, n(row,"last_left_stop"), n(row,"last_center_stop"), n(row,"last_right_stop"),
                    (String)row.get("machine_runtime_json"), ((Number)row.get("created_at")).longValue(), ((Number)row.get("updated_at")).longValue()));
        }
        return result;
    }
    private void ensureMachineTypeColumn() throws SQLException {
        boolean present=rows("PRAGMA table_info(machines)").stream().anyMatch(row->"machine_type".equals(row.get("name")));
        if(!present) sql("ALTER TABLE machines ADD COLUMN machine_type TEXT NOT NULL DEFAULT 'JUGGLER'");
    }
    private void ensureMachineRuntimeColumn() throws SQLException {
        boolean present=rows("PRAGMA table_info(machines)").stream().anyMatch(row->"machine_runtime_json".equals(row.get("name")));
        if(!present) sql("ALTER TABLE machines ADD COLUMN machine_runtime_json TEXT");
    }
    private void ensureMachineStateColumn() throws SQLException {
        boolean present=rows("PRAGMA table_info(player_sessions)").stream().anyMatch(row->"machine_state_json".equals(row.get("name")));
        if(!present) sql("ALTER TABLE player_sessions ADD COLUMN machine_state_json TEXT");
    }
    private void ensureJugglerGodHistoryTable() throws SQLException {
        sql("CREATE TABLE IF NOT EXISTS juggler_god_history(id INTEGER PRIMARY KEY AUTOINCREMENT,machine_id INTEGER NOT NULL,business_period_id TEXT NOT NULL,event_type TEXT NOT NULL CHECK(event_type='GOD'),games INTEGER NOT NULL,occurred_at INTEGER NOT NULL,FOREIGN KEY(machine_id) REFERENCES machines(machine_id),FOREIGN KEY(business_period_id) REFERENCES business_periods(business_period_id))");
    }

    private void ensureMobilePairingTable() throws SQLException {
        sql("CREATE TABLE IF NOT EXISTS mobile_pairings(player_uuid TEXT PRIMARY KEY NOT NULL,token_hash TEXT UNIQUE NOT NULL,created_at INTEGER NOT NULL,last_used_at INTEGER NOT NULL)");
    }

    public Map<String, UUID> mobilePairings() throws SQLException {
        Map<String, UUID> result = new LinkedHashMap<>();
        for (var row : rows("SELECT token_hash,player_uuid FROM mobile_pairings")) {
            result.put((String) row.get("token_hash"), UUID.fromString((String) row.get("player_uuid")));
        }
        return Map.copyOf(result);
    }

    public void saveMobilePairing(UUID owner, String tokenHash, long now) throws Exception {
        Objects.requireNonNull(owner); Objects.requireNonNull(tokenHash);
        if (tokenHash.isBlank()) throw new IllegalArgumentException("tokenHash");
        transaction(() -> {
            sql("DELETE FROM mobile_pairings WHERE player_uuid=? OR token_hash=?", owner.toString(), tokenHash);
            sql("INSERT INTO mobile_pairings(player_uuid,token_hash,created_at,last_used_at) VALUES(?,?,?,?)",
                    owner.toString(), tokenHash, now, now);
            return null;
        });
    }

    public UUID authenticateMobilePairing(String tokenHash, long now) throws SQLException {
        if (tokenHash == null || tokenHash.isBlank()) return null;
        var found = rows("SELECT player_uuid FROM mobile_pairings WHERE token_hash=?", tokenHash);
        if (found.isEmpty()) return null;
        UUID owner = UUID.fromString((String) found.getFirst().get("player_uuid"));
        sql("UPDATE mobile_pairings SET last_used_at=? WHERE token_hash=?", now, tokenHash);
        return owner;
    }

    public void revokeMobilePairing(UUID owner) throws SQLException {
        Objects.requireNonNull(owner);
        sql("DELETE FROM mobile_pairings WHERE player_uuid=?", owner.toString());
    }

    /**
     * Test-only admin role override for the owner of an active GOD-family seat.
     * The session snapshot is authoritative during live play: writing machines alone
     * does not reach the next lever, especially after REPLAY_READY.
     */
    public void forceJugglerGodRoleForSeatedOwner(int id,UUID owner,String role,long now) throws Exception {
        transaction(() -> {
            Machine machine=requireMachine(id);
            if(machine.type()!=MachineType.JUGGLER_GOD&&machine.type()!=MachineType.JUGGLER_GOD_EXTREME)
                throw new DomainException("INVALID_STATE");
            Session session=session(owner);
            if(session==null||session.machine()!=id||session.lifecycle()!=Session.Lifecycle.ACTIVE)
                throw new DomainException("MACHINE_OCCUPIED");
            if(session.state()!=Session.GameState.SEATED_READY&&session.state()!=Session.GameState.REPLAY_READY)
                throw new DomainException("INVALID_STATE");
            JugglerGodRuntime runtime=JugglerGodRuntime.fromJson(
                    session.machineState()!=null?session.machineState().toString():machine.runtimeJson());
            String next=JugglerGodSettingHint.preserve(
                    session.machineState()!=null?session.machineState().toString():machine.runtimeJson(),runtime.forceRole(role).toJson());
            sql("UPDATE player_sessions SET machine_state_json=?,last_activity=? WHERE session_id=?",
                    next,now,session.id().toString());
            sql("UPDATE machines SET machine_runtime_json=?,updated_at=? WHERE machine_id=?",
                    next,now,id);
            return null;
        });
    }

    public void setMachineRuntimeJson(int id, String runtimeJson, long now) throws SQLException {
        requireMachine(id);
        sql("UPDATE machines SET machine_runtime_json=?,updated_at=? WHERE machine_id=?", runtimeJson, now, id);
    }
    private static int n(Map<String, Object> row, String key) { return ((Number) row.get(key)).intValue(); }
    private boolean tableExists(String name) throws SQLException { return !rows("SELECT name FROM sqlite_master WHERE type='table' AND name=?", name).isEmpty(); }
    private String metadata(String key) throws SQLException { var rows = rows("SELECT value FROM metadata WHERE key=?", key); return rows.isEmpty() ? null : (String) rows.getFirst().get("value"); }
    private void metadata(String key, String value) throws SQLException { sql("INSERT INTO metadata(key,value) VALUES(?,?) ON CONFLICT(key) DO UPDATE SET value=excluded.value", key, value); }
    private boolean preserveSkill(Session session) throws SQLException {
        MachineType type=requireMachine(session.machine()).type();
        if(type==MachineType.SKILL_STOP)return !session.ready();
        if(type==MachineType.NO_LCD){
            if(!session.ready())return true;
            // READY does not imply the omen / AT entitlement expired. A
            // rare-triggered omen entry held for the next game is also an
            // entitlement even though the public phase is still NORMAL, so
            // leaving, expiry, restart recovery and machine-type change all
            // preserve it instead of silently dropping it.
            JsonObject machineState=session.machineState();
            if(machineState==null)return false;
            if(machineState.has("noLcdPendingOmen"))return true;
            return machineState.has("noLcdPhase")
                    &&!"NORMAL".equals(machineState.get("noLcdPhase").getAsString());
        }
        if(type!=MachineType.HYPER_DOG)return false;
        if(!session.ready())return true;
        // READY does not imply that the 32 paid-game comeback privilege expired.
        JsonObject machineState=session.machineState();
        if(machineState==null||!machineState.has("hyperDog"))return false;
        var game=jp.pirijuggler.paper.game.hyperdog.HyperDogFullGame
                .restore(machineState.getAsJsonObject("hyperDog"));
        return game.at()!=null||game.comebackPaidLeft()>0||game.normal().waitingForAt();
    }
    private RecoveryStore recovery(){if(recoveryConfig==null||recoverySolver==null)throw new IllegalStateException("Recovery not configured");return new RecoveryStore(this,recoveryConfig,recoverySolver);}
    public int sql(String sql, Object... values) throws SQLException {
        checkThread(); try (PreparedStatement statement = connection.prepareStatement(sql)) {
            for (int i = 0; i < values.length; i++) statement.setObject(i + 1, values[i]);
            return statement.execute() ? 0 : statement.getUpdateCount();
        }
    }
    public List<Map<String, Object>> rows(String sql, Object... values) throws SQLException {
        checkThread(); try (PreparedStatement statement = connection.prepareStatement(sql)) {
            for (int i = 0; i < values.length; i++) statement.setObject(i + 1, values[i]);
            try (ResultSet rows = statement.executeQuery()) {
                List<Map<String, Object>> result = new ArrayList<>();
                while (rows.next()) { Map<String, Object> row = new LinkedHashMap<>();
                    for (int i = 1; i <= rows.getMetaData().getColumnCount(); i++) row.put(rows.getMetaData().getColumnLabel(i), rows.getObject(i)); result.add(row); }
                return result;
            }
        }
    }
    private Map<String, Object> one(String sql, Object... values) throws SQLException { return rows(sql, values).getFirst(); }
    public void shutdown(long now, long graceMs) throws Exception {
        if (connection == null) return;
        transaction(() -> { sql("UPDATE player_sessions SET lifecycle='SUSPENDED_GRACE',lock_expires_at=?,last_activity=? WHERE lifecycle='ACTIVE'", now + graceMs, now); return null; });
        close();
    }
    @Override public void close() throws SQLException {
        checkThread(); if (connection != null) { try { sql("PRAGMA wal_checkpoint(TRUNCATE)"); } finally { connection.close(); connection = null; } }
    }
}
