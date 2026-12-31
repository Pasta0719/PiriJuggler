package jp.pirijuggler.paper.machine;

import com.google.gson.JsonObject;
import jp.pirijuggler.common.protocol.Envelope;
import jp.pirijuggler.common.protocol.EnvelopeCodec;
import jp.pirijuggler.common.protocol.PacketType;
import jp.pirijuggler.common.protocol.Protocol;
import jp.pirijuggler.paper.PiriJugglerPlugin;
import jp.pirijuggler.paper.database.PiriDatabase;
import jp.pirijuggler.paper.session.Session;
import org.bukkit.Bukkit;
import org.bukkit.entity.Player;

import java.util.*;
import java.util.function.BiFunction;
import java.util.function.Predicate;
import java.util.function.Supplier;

/**
 * Main-thread-only public spectator synchronization.
 * Paper remains authoritative; this class never exposes settings, internal roles,
 * premium choices, stop hints, RNG state, Vault data, or held medals.
 */
public final class RemoteMachineSync {
    public static final double VISUAL_RADIUS = RemoteInterestPolicy.ENTER_RADIUS;

    private final PiriJugglerPlugin plugin;
    private final Supplier<PiriDatabase.State> stateSupplier;
    private final Predicate<UUID> compatible;
    private final BiFunction<Session, Long, Session> capture;
    private record DataLamp(long totalGames,long bigCount,long regCount,long atFirstHits,long czAttempts,long upperEntries,long rushCount,long hyperCount) {}
    private final Map<Integer, DataLamp> dataLamp = new HashMap<>();
    private final Map<UUID, Set<Integer>> interests = new HashMap<>();
    private final Map<Integer,Boolean> godFirstBigAudioActive = new HashMap<>();

    public RemoteMachineSync(PiriJugglerPlugin plugin,
                             Supplier<PiriDatabase.State> stateSupplier,
                             Predicate<UUID> compatible,
                             BiFunction<Session, Long, Session> capture) {
        this.plugin = Objects.requireNonNull(plugin);
        this.stateSupplier = Objects.requireNonNull(stateSupplier);
        this.compatible = Objects.requireNonNull(compatible);
        this.capture = Objects.requireNonNull(capture);
    }

    public void viewerReady(Player player) {
        requireMain();
        refreshViewer(player, true);
    }

    public void viewerGone(UUID player) {
        requireMain();
        interests.remove(player);
    }

    public void worldChanged(Player player) {
        requireMain();
        Set<Integer> previous = interests.remove(player.getUniqueId());
        if (previous != null) for (int id : previous) sendRemove(player, id);
        refreshViewer(player, true);
    }

    /** One global 10-tick interest refresh. No per-machine repeating task. */
    public void refreshOnlineViewers() {
        requireMain();
        for (Player player : Bukkit.getOnlinePlayers()) {
            if (compatible.test(player.getUniqueId())) refreshViewer(player, false);
            else interests.remove(player.getUniqueId());
        }
        interests.keySet().removeIf(id -> Bukkit.getPlayer(id) == null);
    }

    /** Create/redefine/remove/enable changes are reflected immediately. */
    public void machineChanged(int machineId) {
        requireMain();
        PiriDatabase.State state = stateSupplier.get();
        Machine machine = state == null ? null : state.machine(machineId);
        if (machine == null) { dataLamp.remove(machineId); godFirstBigAudioActive.remove(machineId); }
        for (Player player : Bukkit.getOnlinePlayers()) {
            UUID viewer = player.getUniqueId();
            if (!compatible.test(viewer)) continue;
            Set<Integer> current = interests.computeIfAbsent(viewer, ignored -> new HashSet<>());
            boolean had = current.contains(machineId);
            Session localSession=state==null?null:state.session(viewer);
            boolean localMachine=localSession!=null&&localSession.machine()==machineId&&localSession.lifecycle()==Session.Lifecycle.ACTIVE;
            boolean wants = machine != null && !localMachine && inRange(player, machine);
            if (had && !wants) {
                current.remove(machineId);
                sendRemove(player, machineId);
            } else if (!had && wants) {
                current.add(machineId);
                sendSnapshot(player, machine);
            } else if (had) {
                sendSnapshot(player, machine);
            }
        }
    }

    public void updateDataLamp(JsonObject snapshot) {
        requireMain();
        if (snapshot == null || !snapshot.has("machineId")) return;
        int machineId = snapshot.get("machineId").getAsInt();
        long totalGames = nonNegative(snapshot, "totalGames");
        long bigCount = nonNegative(snapshot, "bigCount");
        long regCount = nonNegative(snapshot, "regCount");
        Machine machine=currentMachine(machineId);
        boolean hyper=machine!=null&&machine.type()==MachineType.HYPER_DOG;
        DataLamp next = new DataLamp(totalGames,bigCount,regCount,
                hyper?nonNegative(snapshot,"atFirstHits"):0,
                hyper?nonNegative(snapshot,"czAttempts"):0,
                hyper?nonNegative(snapshot,"upperEntries"):0,
                hyper?nonNegative(snapshot,"rushCount"):0,
                hyper?nonNegative(snapshot,"hyperCount"):0);
        DataLamp previous = dataLamp.put(machineId, next);
        if (!next.equals(previous)) broadcastSnapshot(machineId);
    }

    public void publishOwnerError(UUID owner){
        requireMain();
        // Error/rejection beeps are private feedback for the machine operator.
        // Never mirror them into hall REMOTE_MACHINE_SOUND traffic.
    }

    /** Sends a fresh public state to current interested spectators only. */
    public void broadcastSnapshot(int machineId) {
        requireMain();
        PiriDatabase.State state = stateSupplier.get();
        Machine machine = state == null ? null : state.machine(machineId);
        if (machine == null) {
            machineChanged(machineId);
            return;
        }
        forEachViewer(machineId, viewer -> sendSnapshot(viewer, machine));
    }

    /**
     * Translate only already-public owner packets. Hidden fields are deliberately
     * omitted rather than forwarding the original envelope.
     */
    public void publishOwnerPacket(int machineId, Envelope ownerPacket) {
        requireMain();
        if(RemoteAudioPolicy.ownerOnly(ownerPacket.packetType()))return;
        JsonObject source = ownerPacket.payload();
        switch (ownerPacket.packetType()) {
            case PUBLIC_STATE -> broadcastSnapshot(machineId);
            case ACTION_ACCEPTED -> {
                Session current=currentSession(machineId);
                Machine machine=currentMachine(machineId);
                if(current!=null&&machine!=null&&slotAudioMachine(machine.type())
                        &&source.has("action")&&"SPACE_ACTION".equals(source.get("action").getAsString())
                        &&current.publicState().get("gameState").getAsString().contains("BETTED"))
                    audio(machineId,"PLAY","bet",0,1,0,null);
            }
            case SPIN_START -> {
                JsonObject body = base(machineId);
                copyString(source, body, "spinId");
                copyString(source, body, "animation");
                copyObject(source, body, "startPhase");
                copyBoolean(source, body, "godFreeze");
                copySkill(source,body);copyNoLcd(source,body);
                PiriDatabase.State state = stateSupplier.get();
                Session current = state == null ? null : state.sessions().stream()
                        .filter(s -> s.machine() == machineId && s.lifecycle() == Session.Lifecycle.ACTIVE)
                        .findFirst().orElse(null);
                if (current != null) {
                    JsonObject publicState = current.publicState();
                    body.addProperty("stoppedMask", publicState.get("stoppedMask").getAsInt());
                    body.add("displayStops", publicState.getAsJsonObject("displayStops").deepCopy());
                } else {
                    body.addProperty("stoppedMask", 0);
                }
                broadcast(machineId, PacketType.REMOTE_MACHINE_SPIN, body);
                Machine machine=currentMachine(machineId);
                if(machine!=null&&slotAudioMachine(machine.type())){
                    boolean resumed=source.has("animation")&&"RESUME_NORMAL".equals(source.get("animation").getAsString());
                    boolean freeze=source.has("godFreeze")&&source.get("godFreeze").getAsBoolean();
                    if(!resumed){
                        if(freeze){
                            audio(machineId,"STOP_ALL",null,0,1,0,null);
                            audio(machineId,"PLAY","god_freeze",0,1,0,null);
                        }else if(machine.type()==MachineType.NO_LCD&&source.has("animation")
                                &&"REVERSE_FAST".equals(source.get("animation").getAsString()))
                            audio(machineId,"PLAY","hyper_dog_cz_success",0,1,0,null);
                        else audio(machineId,"PLAY","lever",0,1,0,null);
                    }
                    Session live=currentSession(machineId);
                    if(live!=null){
                        JsonObject ps=live.publicState();
                        boolean first=ps.has("godFirstBigAudio")&&ps.get("godFirstBigAudio").getAsBoolean();
                        if(first&&"BIG_SPINNING".equals(ps.get("gameState").getAsString()))
                            audio(machineId,"LOOP_START","god_big_bgm",0,1,0,null);
                    }
                }
            }
            case REEL_STOP -> {
                JsonObject body = base(machineId);
                copyString(source, body, "spinId");
                copyString(source, body, "reel");
                copyInt(source, body, "stopIndex");
                copyInt(source, body, "durationMs");
                copyBoolean(source, body, "automatic");
                copyString(source, body, "noLcdFlash");
                broadcast(machineId, PacketType.REMOTE_MACHINE_STOP, body);
                Machine machine=currentMachine(machineId);
                if(machine!=null&&slotAudioMachine(machine.type())){
                    Session live=currentSession(machineId);JsonObject ps=live==null?null:live.publicState();
                    boolean freeze=ps!=null&&ps.has("godFreeze")&&ps.get("godFreeze").getAsBoolean()
                            &&(machine.type()==MachineType.JUGGLER_GOD||machine.type()==MachineType.JUGGLER_GOD_EXTREME);
                    boolean automatic=source.has("automatic")&&source.get("automatic").getAsBoolean();
                    if(freeze){
                        int ordinal=Math.max(1,Math.min(3,Integer.bitCount(ps.get("stoppedMask").getAsInt())));
                        audio(machineId,"PLAY","god_stop_"+ordinal,0,1,0,null);
                    }else if(automatic){
                        if("LEFT".equals(source.has("reel")?source.get("reel").getAsString():""))
                            audio(machineId,"PLAY","notice",0,1,0,null);
                    }else audio(machineId,"PLAY","stop",0,1,0,null);
                }
            }
            case TENPAI_SOUND -> {
                Machine machine=currentMachine(machineId);
                if(machine!=null&&slotAudioMachine(machine.type()))audio(machineId,"PLAY","tenpai",0,1,0,null);
            }
            case NOTICE -> {
                JsonObject body = base(machineId);
                copyString(source, body, "spinId");
                copyString(source, body, "lamp");
                copyString(source, body, "pattern");
                broadcast(machineId, PacketType.REMOTE_MACHINE_NOTICE, body);
                Machine machine=currentMachine(machineId);
                if(machine!=null&&slotAudioMachine(machine.type())&&source.has("sound")){
                    String requested=source.get("sound").getAsString();
                    JsonObject extra=new JsonObject();copyString(source,extra,"spinId");copyBoolean(source,extra,"skillChallengeSuccess");
                    switch(requested){
                        case "NOTICE" -> audio(machineId,"PLAY","notice",0,1,0,extra);
                        case "NOTICE_STRONG" -> audio(machineId,"PLAY","notice_strong",0,1,0,extra);
                        case "NOTICE_X5" -> audio(machineId,"PLAY","notice",0,5,100,extra);
                        default -> { }
                    }
                }
            }
            case BONUS_START -> {
                JsonObject body = base(machineId);
                body.addProperty("active", true);
                copyString(source, body, "bonusType");
                if (source.has("count")) copyInt(source, body, "count");
                Session current=currentSession(machineId);
                JsonObject publicState=current==null?null:current.publicState();
                boolean first=publicState!=null&&publicState.has("godFirstBigAudio")&&publicState.get("godFirstBigAudio").getAsBoolean();
                body.addProperty("godFirstBigAudio",first);
                if(publicState!=null&&publicState.has("godPresentationStartMs"))
                    body.addProperty("godPresentationStartMs",publicState.get("godPresentationStartMs").getAsLong());
                broadcast(machineId, PacketType.REMOTE_MACHINE_BONUS, body);
                Machine machine=currentMachine(machineId);
                if(machine!=null&&slotAudioMachine(machine.type())&&source.has("bonusType")){
                    String type=source.get("bonusType").getAsString();
                    if("BIG".equals(type)){
                        godFirstBigAudioActive.put(machineId,first);
                        if(first){
                            long start=publicState!=null&&publicState.has("godPresentationStartMs")?publicState.get("godPresentationStartMs").getAsLong():0L;
                            JsonObject timing=new JsonObject();if(start>0)timing.addProperty("atEpochMs",start);
                            audio(machineId,"PLAY","god_bonus_start",0,1,0,timing);
                        }else{
                            audio(machineId,"PLAY","bonus_start",0,1,0,null);
                            audio(machineId,"LOOP_START","big_bgm",4500,1,0,null);
                        }
                    }else if("REG".equals(type)){
                        godFirstBigAudioActive.put(machineId,false);
                        audio(machineId,"LOOP_START","reg_bgm",0,1,0,null);
                    }
                }
            }
            case BONUS_END -> {
                JsonObject body = base(machineId);
                body.addProperty("active", false);
                copyString(source, body, "bonusType");
                if (source.has("finalCount")) copyInt(source, body, "finalCount");
                broadcast(machineId, PacketType.REMOTE_MACHINE_BONUS, body);
                Machine machine=currentMachine(machineId);
                if(machine!=null&&slotAudioMachine(machine.type())&&source.has("bonusType")){
                    String type=source.get("bonusType").getAsString();
                    audio(machineId,"LOOP_STOP",null,0,1,0,null);
                    if("BIG".equals(type)){
                        boolean first=source.has("godFirstBigAudio")&&source.get("godFirstBigAudio").getAsBoolean()
                                ||godFirstBigAudioActive.getOrDefault(machineId,false);
                        audio(machineId,"PLAY",RemoteAudioPolicy.bigEndSound(first),0,1,0,null);
                    }
                    godFirstBigAudioActive.remove(machineId);
                }
            }
            case PAYOUT -> {
                Machine machine=currentMachine(machineId);
                if(machine!=null&&slotAudioMachine(machine.type()))audio(machineId,"PLAY","payout",0,1,0,null);
            }
            case PACHINKO_EVENT -> {
                JsonObject body=base(machineId);
                copyLong(source,body,"ballSequenceId");copyString(source,body,"side");copyString(source,body,"outcome");
                copyLong(source,body,"seed");copyLong(source,body,"startTime");
                broadcast(machineId,PacketType.PACHINKO_EVENT,body);
            }
            default -> { }
        }
    }

    public void clear() {
        requireMain();
        interests.clear();
        dataLamp.clear();
        godFirstBigAudioActive.clear();
    }

    private void refreshViewer(Player player, boolean forceSnapshot) {
        PiriDatabase.State state = stateSupplier.get();
        if (state == null || !player.isOnline() || !compatible.test(player.getUniqueId())) {
            interests.remove(player.getUniqueId());
            return;
        }
        Set<Integer> current = interests.computeIfAbsent(player.getUniqueId(), ignored -> new HashSet<>());
        Set<Integer> desired = new HashSet<>();
        Session localSession=state.session(player.getUniqueId());
        for (Machine machine : state.machines()) {
            boolean localMachine=localSession!=null&&localSession.machine()==machine.id()&&localSession.lifecycle()==Session.Lifecycle.ACTIVE;
            if (!machine.deleted()
                    && !HyperDogOwnerView.shouldExcludeOwner(localMachine,machine)
                    && inRange(player, machine, current.contains(machine.id())))
                desired.add(machine.id());
        }
        for (int id : new HashSet<>(current)) {
            if (!desired.contains(id)) {
                current.remove(id);
                sendRemove(player, id);
            }
        }
        for (int id : desired) {
            Machine machine = state.machine(id);
            if (machine == null) continue;
            if (current.add(id) || forceSnapshot) sendSnapshot(player, machine);
        }
    }

    private boolean inRange(Player player, Machine machine) {
        return inRange(player, machine, false);
    }

    private boolean inRange(Player player, Machine machine, boolean currentlyInterested) {
        if (!player.getWorld().getUID().equals(machine.location().world())) return false;
        double dx = player.getLocation().getX() - (machine.location().x() + 0.5);
        double dy = player.getLocation().getY() - (machine.location().y() + 0.5);
        double dz = player.getLocation().getZ() - (machine.location().z() + 0.5);
        return RemoteInterestPolicy.contains(dx * dx + dy * dy + dz * dz, currentlyInterested);
    }

    private void sendSnapshot(Player viewer, Machine machine) {
        PiriDatabase.State state = stateSupplier.get();
        if (state == null || machine.deleted() || !viewer.isOnline()) return;

        Session session = state.sessions().stream()
                .filter(s -> s.machine() == machine.id() && s.ownsLock())
                .findFirst().orElse(null);

        JsonObject body = placement(machine);
        DataLamp stats = dataLamp.getOrDefault(machine.id(), new DataLamp(0, 0, 0, 0, 0, 0, 0, 0));
        body.addProperty("totalGames", stats.totalGames());
        body.addProperty("bigCount", stats.bigCount());
        body.addProperty("regCount", stats.regCount());
        if(machine.type()==MachineType.HYPER_DOG){
            body.addProperty("atFirstHits",stats.atFirstHits());
            body.addProperty("czAttempts",stats.czAttempts());
            body.addProperty("upperEntries",stats.upperEntries());
            body.addProperty("rushCount",stats.rushCount());
            body.addProperty("hyperCount",stats.hyperCount());
        }
        body.addProperty("enabled", machine.enabled());
        body.addProperty("occupied", state.busy(machine.id()));

        if (session == null) {
            // No lock-owning session remains: render the machine row's final authoritative stops.
            body.addProperty("gameState", "IDLE");
            body.add("displayStops", stops(machine.left(), machine.center(), machine.right()));
            body.addProperty("stoppedMask", 7);
            body.addProperty("lampOn", false);
            // A stopped machine can retain its 100G hint until the next normal lever.
            String hintColor="OFF";
            String rawRuntime=machine.runtimeJson();
            if(rawRuntime!=null&&!rawRuntime.isBlank()){
                try{
                    JsonObject persisted=com.google.gson.JsonParser.parseString(rawRuntime).getAsJsonObject();
                    if(persisted.has("settingHintColor"))hintColor=persisted.get("settingHintColor").getAsString();
                }catch(RuntimeException ignored){hintColor="OFF";}
            }
            body.addProperty("settingHintColor",hintColor);
            body.addProperty("credit", 0);
            body.addProperty("pay", 0);
            body.addProperty("bonusCount", 0);
            body.addProperty("bonusMode", "NONE");
            body.addProperty("godFreeze", false);
            body.addProperty("godPresentationStartMs", 0L);
            body.addProperty("spinning", false);
        } else {
            // ACTIVE and SUSPENDED_GRACE both retain the public reel state. ESC only closes
            // the owner's UI; it must not visually stop a reel that is still spinning.
            JsonObject publicState = session.publicState();
            String gameState = publicState.get("gameState").getAsString();
            body.addProperty("gameState", gameState);
            body.add("displayStops", publicState.getAsJsonObject("displayStops").deepCopy());
            body.addProperty("stoppedMask", publicState.get("stoppedMask").getAsInt());
            body.addProperty("lampOn", publicState.get("lampOn").getAsBoolean());
            body.addProperty("settingHintColor",publicState.has("settingHintColor")
                    ?publicState.get("settingHintColor").getAsString():"OFF");
            body.addProperty("credit", publicState.get("credit").getAsLong());
            body.addProperty("pay", publicState.get("pay").getAsLong());
            body.addProperty("bonusCount", publicState.get("bonusCount").getAsLong());
            body.addProperty("bonusMode", publicBonusMode(gameState));
            copySkill(publicState,body);copyNoLcd(publicState,body);
            body.addProperty("godFreeze", publicState.has("godFreeze")&&publicState.get("godFreeze").getAsBoolean());
            body.addProperty("godPresentationStartMs", publicState.has("godPresentationStartMs")
                    ?publicState.get("godPresentationStartMs").getAsLong():0L);
            boolean firstGodBig=publicState.has("godFirstBigAudio")&&publicState.get("godFirstBigAudio").getAsBoolean();
            body.addProperty("godFirstBigAudio",firstGodBig);
            if(firstGodBig)godFirstBigAudioActive.put(machine.id(),true);
            else if(!gameState.startsWith("BIG_"))godFirstBigAudioActive.remove(machine.id());

            boolean spinning = gameState.endsWith("_SPINNING");
            if(machine.type()==MachineType.PACHINKO&&session.machineState()!=null){
                var pachinko=jp.pirijuggler.paper.game.pachinko.PachinkoRuntime.fromJson(session.machineState().toString());
                body.addProperty("pachinkoPresentation",pachinko.presentation().name());
                body.addProperty("pachinkoBallSequenceId",pachinko.ballSequenceId());
                body.addProperty("pachinkoOutcome",pachinko.presentation()==jp.pirijuggler.paper.game.pachinko.PachinkoRuntime.Presentation.RIGHT_KURUN?pachinko.rightOutcome().name():(pachinko.initialHitCommitted()?"V":"OUT"));
                body.addProperty("pachinkoStartTime",pachinko.lastActivity());
                body.addProperty("pachinkoSeed",jp.pirijuggler.paper.game.pachinko.PachinkoGameEngine.presentationSeed(session.id(),machine.id(),pachinko.ballSequenceId()));
            }
            body.addProperty("spinning", spinning);
            if (spinning) {
                Session sampled;
                try { sampled = capture.apply(session, System.nanoTime()); }
                catch (RuntimeException ignored) { sampled = session; }
                String spinId = sampled.text("spin_id");
                if (spinId != null) body.addProperty("spinId", spinId);
                body.addProperty("animation", "RESUME_NORMAL");
                JsonObject phase = new JsonObject();
                phase.addProperty("left", number(sampled, "phase_left", machine.left()));
                phase.addProperty("center", number(sampled, "phase_center", machine.center()));
                phase.addProperty("right", number(sampled, "phase_right", machine.right()));
                body.add("startPhase", phase);
            }
        }
        HyperDogRemoteSnapshot.correct(machine,session,body);
        send(viewer, PacketType.REMOTE_MACHINE_SNAPSHOT, body);
    }

    private Machine currentMachine(int machineId){
        PiriDatabase.State state=stateSupplier.get();
        return state==null?null:state.machine(machineId);
    }

    private Session currentSession(int machineId){
        PiriDatabase.State state=stateSupplier.get();
        return state==null?null:state.sessions().stream().filter(s->s.machine()==machineId&&s.ownsLock()).findFirst().orElse(null);
    }

    private static boolean slotAudioMachine(MachineType type){
        return type==MachineType.JUGGLER||type==MachineType.JUGGLER_GOD||type==MachineType.JUGGLER_GOD_EXTREME||type==MachineType.SKILL_STOP||type==MachineType.HYPER_DOG||type==MachineType.NO_LCD;
    }

    private void audio(int machineId,String op,String sound,long delayMs,int count,long spacingMs,JsonObject extra){
        JsonObject body=base(machineId);body.addProperty("op",op);
        if(sound!=null)body.addProperty("sound",sound);
        if(delayMs>0)body.addProperty("delayMs",delayMs);
        if(count>1)body.addProperty("count",count);
        if(spacingMs>0)body.addProperty("spacingMs",spacingMs);
        if(extra!=null)for(String key:extra.keySet())body.add(key,extra.get(key).deepCopy());
        broadcast(machineId,PacketType.REMOTE_MACHINE_SOUND,body);
    }

    private static long nonNegative(JsonObject body, String key) {
        if (!body.has(key) || !body.get(key).isJsonPrimitive() || !body.getAsJsonPrimitive(key).isNumber())
            throw new IllegalArgumentException(key);
        long value = body.get(key).getAsLong();
        if (value < 0) throw new IllegalArgumentException(key);
        return value;
    }

    private static void copyLong(JsonObject source,JsonObject target,String key){if(source.has(key))target.addProperty(key,source.get(key).getAsLong());}

        private static void copySkill(JsonObject source,JsonObject target){
        if(source.has("skillRemaining")){
            jp.pirijuggler.common.protocol.SkillStopPresentation.read(source).write(target);
        }
    }

    private static void copyNoLcd(JsonObject source,JsonObject target){
        if(source.has("noLcdPhase")){
            var presentation=new jp.pirijuggler.common.protocol.NoLcdPresentation(
                    source.get("noLcdPhase").getAsString(),
                    source.get("noLcdRemaining").getAsInt(),
                    source.get("noLcdBlueStockLamp").getAsBoolean());
            target.addProperty("noLcdPhase",presentation.phase());
            target.addProperty("noLcdRemaining",presentation.remaining());
            target.addProperty("noLcdBlueStockLamp",presentation.blueStockLamp());
            // Reverse-spin presentation timing, so a snapshot taken inside
            // the 700 ms window reconstructs the animation instead of
            // snapping spectators to the aligned stops.
            if(source.has("noLcdReverseStartMs"))
                target.addProperty("noLcdReverseStartMs",source.get("noLcdReverseStartMs").getAsLong());
            if(source.has("noLcdReverseEntry"))
                target.addProperty("noLcdReverseEntry",source.get("noLcdReverseEntry").getAsBoolean());
            if(source.has("noLcdReversePhase"))
                target.addProperty("noLcdReversePhase",source.get("noLcdReversePhase").getAsString());
            if(source.has("noLcdReverseDisplayedPhase"))
                target.addProperty("noLcdReverseDisplayedPhase",source.get("noLcdReverseDisplayedPhase").getAsString());
            if(source.has("noLcdReverseDisplayedRemaining"))
                target.addProperty("noLcdReverseDisplayedRemaining",source.get("noLcdReverseDisplayedRemaining").getAsInt());
            if(source.has("noLcdReverseDisplayedBlueStockLamp"))
                target.addProperty("noLcdReverseDisplayedBlueStockLamp",source.get("noLcdReverseDisplayedBlueStockLamp").getAsBoolean());
            if(source.has("noLcdReverseDisplayedLampOn"))
                target.addProperty("noLcdReverseDisplayedLampOn",source.get("noLcdReverseDisplayedLampOn").getAsBoolean());
        }
    }

    private static double number(Session session, String key, double fallback) {
        Object value = session.snapshot().get(key);
        return value instanceof Number n ? n.doubleValue() : fallback;
    }

    private static String publicBonusMode(String gameState) {
        if (gameState.startsWith("BIG_")) return "BIG";
        if (gameState.startsWith("REG_")) return "REG";
        return "NONE";
    }

    private static JsonObject placement(Machine machine) {
        JsonObject body = base(machine.id());
        body.addProperty("world", machine.location().world().toString());
        body.addProperty("worldName", machine.location().worldName());
        org.bukkit.World machineWorld = Bukkit.getWorld(machine.location().world());
        if (machineWorld != null) body.addProperty("dimension", machineWorld.getKey().toString());
        body.addProperty("x", machine.location().x());
        body.addProperty("y", machine.location().y());
        body.addProperty("z", machine.location().z());
        body.addProperty("facing", machine.location().facing());
        body.addProperty("machineType", machine.type().name());
        return body;
    }

    private static JsonObject stops(int left, int center, int right) {
        JsonObject result = new JsonObject();
        result.addProperty("left", left);
        result.addProperty("center", center);
        result.addProperty("right", right);
        return result;
    }

    private void broadcast(int machineId, PacketType type, JsonObject body) {
        forEachViewer(machineId, viewer -> send(viewer, type, body));
    }

    private void forEachViewer(int machineId, java.util.function.Consumer<Player> action) {
        PiriDatabase.State state = stateSupplier.get();
        Machine machine = state == null ? null : state.machine(machineId);
        if (machine == null || machine.deleted()) return;
        for (Player viewer : Bukkit.getOnlinePlayers()) {
            UUID viewerId = viewer.getUniqueId();
            if (!compatible.test(viewerId)) continue;
            Session own = state.session(viewerId);
            // The seated HYPER_DOG player also needs live world-view events.
            // Other machine types retain their established owner exclusion.
            boolean activeOwner=own != null && own.machine() == machineId
                    && own.lifecycle() == Session.Lifecycle.ACTIVE;
            if (HyperDogOwnerView.shouldExcludeOwner(activeOwner,machine)) continue;
            Set<Integer> current = interests.computeIfAbsent(viewerId, ignored -> new HashSet<>());
            if (!current.contains(machineId)) {
                if (!inRange(viewer, machine)) continue;
                current.add(machineId);
                sendSnapshot(viewer, machine);
            }
            action.accept(viewer);
        }
    }

    private void sendRemove(Player viewer, int machineId) {
        send(viewer, PacketType.REMOTE_MACHINE_REMOVE, base(machineId));
    }

    private void send(Player viewer, PacketType type, JsonObject body) {
        if (!viewer.isOnline()) return;
        viewer.sendPluginMessage(plugin, Protocol.CHANNEL,
                EnvelopeCodec.encode(new Envelope(Protocol.VERSION, type, body)));
    }

    private static JsonObject base(int machineId) {
        JsonObject body = new JsonObject();
        body.addProperty("machineId", machineId);
        return body;
    }

    private static void copyString(JsonObject from, JsonObject to, String name) {
        if (from.has(name) && from.get(name).isJsonPrimitive() && from.getAsJsonPrimitive(name).isString())
            to.addProperty(name, from.get(name).getAsString());
    }

    private static void copyInt(JsonObject from, JsonObject to, String name) {
        if (from.has(name) && from.get(name).isJsonPrimitive() && from.getAsJsonPrimitive(name).isNumber())
            to.addProperty(name, from.get(name).getAsInt());
    }

    private static void copyBoolean(JsonObject from, JsonObject to, String name) {
        if (from.has(name) && from.get(name).isJsonPrimitive() && from.getAsJsonPrimitive(name).isBoolean())
            to.addProperty(name, from.get(name).getAsBoolean());
    }

    private static void copyObject(JsonObject from, JsonObject to, String name) {
        if (from.has(name) && from.get(name).isJsonObject()) to.add(name, from.getAsJsonObject(name).deepCopy());
    }

    private static void requireMain() {
        if (!Bukkit.isPrimaryThread()) throw new IllegalStateException("Remote machine sync requires Paper main thread");
    }
}
