package jp.pirijuggler.paper.database;

import jp.pirijuggler.paper.game.GameTransition;
import jp.pirijuggler.paper.game.NormalGame;
import jp.pirijuggler.paper.machine.DomainException;
import jp.pirijuggler.paper.session.Session;
import java.util.*;

/** Atomic session, statistics, graph and server transaction receipt on the DB executor. */
public final class GameStore {
    private static final List<String> COLUMNS=List.of("game_state","credit","held_medals","spin_id","internal_role","premium_type","notice_state","lamp_on","bonus_type","bonus_payout_count","current_bet","pay_display","display_left_stop","display_center_stop","display_right_stop","stopped_mask","phase_left","phase_center","phase_right","motion_profile","machine_state_json","last_client_sequence","last_activity");
    private final PiriDatabase db;
    public GameStore(PiriDatabase db){this.db=db;}

    /** Compatibility overload for legacy NormalGame tests/callers during multi-engine migration. */
    public Session commit(NormalGame.Transition action) throws Exception {
        return commit(new GameTransition(
                action.transaction(), action.before(), action.after(), action.bet(), action.payout(),
                action.normalSpins(), action.finished(), action.lever(), action.bonusStarted(),
                action.bonusEnded(), action.publicDelayMs(), action.packets(), action.afterStart(),
                action.scheduled().stream().map(e->new GameTransition.Scheduled(e.delayMs(),e.packet())).toList(),
                null));
    }

    public Session commit(GameTransition action) throws Exception {
        // Native HYPER_DOG never passes through BIG/REG statistics. Use the
        // already-audited dedicated atomic wallet + reel + event journal
        // transaction. The other machine families retain this entire method.
        var special=action.after().machineState();
        if(special!=null&&special.has("hyperDog")){
            var state=jp.pirijuggler.paper.game.hyperdog.HyperDogFullGame
                    .restore(special.getAsJsonObject("hyperDog"));
            var reel=special.has("reel")?special.getAsJsonObject("reel"):null;
            return new jp.pirijuggler.paper.game.hyperdog.HyperDogStateStore(db)
                    .commit(action.before().player(),action.before().id(),
                            action.before().machine(),action.before().sequence(),
                            action.after().sequence(),state,reel,
                            action.after().number("last_activity"),
                            new int[]{
                                Math.toIntExact(action.after().number("display_left_stop")),
                                Math.toIntExact(action.after().number("display_center_stop")),
                                Math.toIntExact(action.after().number("display_right_stop"))
                            });
        }
        return db.transaction(()->{
            Session before=action.before(),after=action.after();String receipt="GAME_TX:"+action.transaction();
            var done=db.rows("SELECT value FROM metadata WHERE key=?",receipt);
            if(!done.isEmpty()) {
                if(!before.id().toString().equals(done.getFirst().get("value")))throw new IllegalStateException("Transaction identity mismatch");
                var rows=db.rows("SELECT * FROM player_sessions WHERE player_uuid=?",before.player().toString());
                if(rows.isEmpty())throw new DomainException("SESSION_MISMATCH");
                return new Session(rows.getFirst());
            }
            if(!before.id().equals(after.id())||!before.player().equals(after.player())||before.machine()!=after.machine()||after.sequence()<=before.sequence())throw new IllegalArgumentException("Invalid game transaction");
            var params=new ArrayList<Object>();for(String column:COLUMNS)params.add(after.snapshot().get(column));
            params.add(before.id().toString());params.add(before.sequence());params.add(before.text("game_state"));params.add(before.number("credit"));params.add(before.number("held_medals"));
            int changed=db.sql("UPDATE player_sessions SET "+String.join(",",COLUMNS.stream().map(c->c+"=?").toList())+" WHERE session_id=? AND last_client_sequence=? AND game_state=? AND credit=? AND held_medals=? AND lifecycle='ACTIVE'",params.toArray());
            if(changed!=1)throw new DomainException("SEQUENCE_OLD");

            boolean normalResult=action.finished()&&before.state()==Session.GameState.NORMAL_SPINNING;
            boolean graphPoint=normalResult||action.bonusEnded();
            boolean statsMutation=action.bet()!=0||action.payout()!=0||action.normalSpins()!=0||action.bonusStarted()!=null||action.bonusEnded();
            if(statsMutation||graphPoint){
                String period=before.text("source_business_period_id");
                var stats=db.rows("SELECT total_games,big_count,reg_count,current_games,today_difference,today_max_difference FROM machine_period_stats WHERE machine_id=? AND business_period_id=?",before.machine(),period).getFirst();
                long difference=Math.addExact(((Number)stats.get("today_difference")).longValue(),(long)action.payout()-action.bet());
                long total=Math.addExact(((Number)stats.get("total_games")).longValue(),action.normalSpins());
                long current=Math.addExact(((Number)stats.get("current_games")).longValue(),action.normalSpins());
                long max=Math.max(((Number)stats.get("today_max_difference")).longValue(),difference);
                long big=((Number)stats.get("big_count")).longValue(),reg=((Number)stats.get("reg_count")).longValue();
                if(action.bonusStarted()!=null){
                    if(action.bonusStarted().equals("BIG"))big=Math.addExact(big,1);else if(action.bonusStarted().equals("REG"))reg=Math.addExact(reg,1);else throw new IllegalArgumentException("Unknown bonus type");
                    var machineState=after.machineState();
                    boolean godStart=machineState!=null&&machineState.has("lastEvent")&&"GOD_STARTED".equals(machineState.get("lastEvent").getAsString());
                    if(godStart){
                        db.sql("INSERT INTO juggler_god_history(machine_id,business_period_id,event_type,games,occurred_at) VALUES(?,?,'GOD',?,?)",before.machine(),period,current,after.number("last_activity"));
                        db.sql("INSERT INTO bonus_history(machine_id,business_period_id,bonus_type,games,occurred_at) VALUES(?,?,'BIG',0,?)",before.machine(),period,after.number("last_activity"));
                    }else{
                        // A bonus counted while a bonus/AT is already running
                        // (NO_LCD continuation red sets and blue stocks) has
                        // zero normal games since the previous counted bonus,
                        // like a GOD-chain BIG; current_games itself still
                        // resets only when the whole bonus/AT ends.
                        boolean inBonus=before.state().name().startsWith("BIG_")||before.state().name().startsWith("REG_");
                        db.sql("INSERT INTO bonus_history(machine_id,business_period_id,bonus_type,games,occurred_at) VALUES(?,?,?,?,?)",before.machine(),period,action.bonusStarted(),inBonus?0:current,after.number("last_activity"));
                    }
                }
                if(action.bonusEnded())current=0;
                if(statsMutation)db.sql("UPDATE machine_period_stats SET total_games=?,big_count=?,reg_count=?,current_games=?,today_difference=?,today_max_difference=?,last_bonus_type=COALESCE(?,last_bonus_type),last_bonus_at=CASE WHEN ? IS NULL THEN last_bonus_at ELSE ? END WHERE machine_id=? AND business_period_id=?",
                        total,big,reg,current,difference,max,action.bonusStarted(),action.bonusStarted(),after.number("last_activity"),before.machine(),period);
                if(graphPoint)db.sql("INSERT INTO graph_points(machine_id,business_period_id,game,difference,occurred_at) VALUES(?,?,?,?,?)",before.machine(),period,total,difference,after.number("last_activity"));
            }

            // Intermediate reel stops already live durably in player_sessions. The machine row
            // only needs a stop refresh when the spin actually finishes; recovery settles any
            // interrupted active session from the session snapshot.
            if(action.finished()||action.machineRuntimeJson()!=null){
                if(action.machineRuntimeJson()!=null)
                    db.sql("UPDATE machines SET last_left_stop=?,last_center_stop=?,last_right_stop=?,machine_runtime_json=?,updated_at=? WHERE machine_id=?",
                            after.number("display_left_stop"),after.number("display_center_stop"),after.number("display_right_stop"),action.machineRuntimeJson(),after.number("last_activity"),before.machine());
                else
                    db.sql("UPDATE machines SET last_left_stop=?,last_center_stop=?,last_right_stop=?,updated_at=? WHERE machine_id=?",
                            after.number("display_left_stop"),after.number("display_center_stop"),after.number("display_right_stop"),after.number("last_activity"),before.machine());
            }
            db.sql("INSERT INTO metadata(key,value) VALUES(?,?)",receipt,before.id().toString());
            return after;
        });
    }
    public void saveMotion(Session snapshot) throws Exception {
        db.sql("UPDATE player_sessions SET phase_left=?,phase_center=?,phase_right=? WHERE session_id=? AND last_client_sequence=?",snapshot.snapshot().get("phase_left"),snapshot.snapshot().get("phase_center"),snapshot.snapshot().get("phase_right"),snapshot.id().toString(),snapshot.sequence());
    }
}
