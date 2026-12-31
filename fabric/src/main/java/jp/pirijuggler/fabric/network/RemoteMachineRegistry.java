package jp.pirijuggler.fabric.network;

import com.google.gson.JsonObject;
import jp.pirijuggler.common.protocol.Envelope;
import jp.pirijuggler.common.protocol.PacketType;
import jp.pirijuggler.common.protocol.SkillStopPresentation;
import jp.pirijuggler.common.reel.ReelMotion;

import java.util.*;
import java.util.function.LongSupplier;

/**
 * Client-side cache of public remote-machine state.
 * Phase12 stores/validates state only; Phase13 renders this cache.
 */
public final class RemoteMachineRegistry {
    private static final Set<PacketType> TYPES = EnumSet.of(
            PacketType.REMOTE_MACHINE_SNAPSHOT,
            PacketType.REMOTE_MACHINE_SPIN,
            PacketType.REMOTE_MACHINE_STOP,
            PacketType.REMOTE_MACHINE_NOTICE,
            PacketType.REMOTE_MACHINE_BONUS,
            PacketType.REMOTE_MACHINE_REMOVE,
            PacketType.REMOTE_MACHINE_SOUND,
            PacketType.PACHINKO_EVENT
    );
    private final Map<Integer, JsonObject> machines = new HashMap<>();
    private final Map<Integer, RemoteMachineViewState> views = new HashMap<>();
    private final Collection<RemoteMachineViewState> liveViews = Collections.unmodifiableCollection(views.values());
    private final Map<Integer,SkillStopPresentation.NoticeGate> skillNotices=new HashMap<>();
    private Integer skillSuccessSound;
    private final ArrayDeque<AudioEvent> soundEvents=new ArrayDeque<>();
    public record AudioEvent(int machineId,String op,String sound,long delayMs,int count,long spacingMs){}
    private final ArrayDeque<AudioEvent> audioEvents=new ArrayDeque<>();
    private final LongSupplier time,wallTimeMs;

    public RemoteMachineRegistry() {
        this(System::nanoTime,System::currentTimeMillis);
    }

    RemoteMachineRegistry(LongSupplier time) {
        this(time,System::currentTimeMillis);
    }

    RemoteMachineRegistry(LongSupplier time,LongSupplier wallTimeMs) {
        this.time = Objects.requireNonNull(time);
        this.wallTimeMs = Objects.requireNonNull(wallTimeMs);
    }

    public static boolean isRemote(PacketType type) {
        return TYPES.contains(type);
    }

    /**
     * Malformed remote traffic is isolated to the referenced machine and never
     * invalidates the gameplay handshake/session.
     */
    public void receive(Envelope envelope) {
        if (!isRemote(envelope.packetType())) return;
        JsonObject body = envelope.payload();
        Integer machineId = safeMachineId(body);
        try {
            if (machineId == null || machineId <= 0) throw new IllegalArgumentException("machineId");
            switch (envelope.packetType()) {
                case REMOTE_MACHINE_SNAPSHOT -> {
                    boolean fresh=!views.containsKey(machineId);
                    applySnapshot(machineId, body);
                    RemoteMachineViewState previous=views.get(machineId);
                    RemoteMachineViewState view=RemoteMachineViewState.fromSnapshot(machineId, body, time.getAsLong(), wallTimeMs.getAsLong());
                    // A snapshot can land inside the NO_LCD reverse spin;
                    // keep its trajectory and chance-lamp blink running
                    // instead of snapping to the aligned stops.
                    view.inheritNoLcdReverse(previous, time.getAsLong());
                    views.put(machineId, view);
                    if(fresh)audioEvents.add(new AudioEvent(machineId,"SYNC",null,0,1,0));
                }
                case REMOTE_MACHINE_SPIN -> {
                    mutate(machineId, current -> {
                    requireString(body, "spinId");
                    UUID.fromString(body.get("spinId").getAsString());
                    requireString(body, "animation");
                    ReelMotion.Profile.valueOf(body.get("animation").getAsString());
                    JsonObject phase = requireObject(body, "startPhase");
                    requireNumber(phase, "left"); requireNumber(phase, "center"); requireNumber(phase, "right");
                    current.addProperty("spinning", true);
                    current.addProperty("spinId", body.get("spinId").getAsString());
                    current.addProperty("animation", body.get("animation").getAsString());
                    current.add("startPhase", phase.deepCopy());
                    if("SKILL_STOP".equals(current.get("machineType").getAsString()))SkillStopPresentation.read(body).write(current);
                    if("NO_LCD".equals(current.get("machineType").getAsString()))jp.pirijuggler.common.protocol.NoLcdPresentation.read(body).write(current);
                    if(body.has("godFreeze")){
                        requireBoolean(body,"godFreeze");
                        current.addProperty("godFreeze",body.get("godFreeze").getAsBoolean());
                    }else current.addProperty("godFreeze",false);
                    int stoppedMask = body.has("stoppedMask") && body.get("stoppedMask").isJsonPrimitive()
                            && body.getAsJsonPrimitive("stoppedMask").isNumber()
                            ? body.get("stoppedMask").getAsInt() : 0;
                    if (stoppedMask < 0 || stoppedMask > 7) throw new IllegalArgumentException("stoppedMask");
                    current.addProperty("stoppedMask", stoppedMask);
                    if (body.has("displayStops") && body.get("displayStops").isJsonObject()) {
                        JsonObject displayStops = body.getAsJsonObject("displayStops");
                        validateStop(displayStops, "left"); validateStop(displayStops, "center"); validateStop(displayStops, "right");
                        current.add("displayStops", displayStops.deepCopy());
                    }
                    });
                    RemoteMachineViewState view = views.get(machineId);
                    if (view != null) view.applySpin(body, time.getAsLong());
                }
                case REMOTE_MACHINE_STOP -> {
                    mutate(machineId, current -> {
                    requireString(body, "spinId");
                    UUID.fromString(body.get("spinId").getAsString());
                    requireString(body, "reel");
                    requireNumber(body, "stopIndex"); requireNumber(body, "durationMs");
                    String reel = body.get("reel").getAsString();
                    if (!Set.of("LEFT","CENTER","RIGHT").contains(reel)) throw new IllegalArgumentException("reel");
                    int stop = body.get("stopIndex").getAsInt();
                    if (stop < 0 || stop >= 21) throw new IllegalArgumentException("stopIndex");
                    if (body.get("durationMs").getAsInt() < 0) throw new IllegalArgumentException("durationMs");
                    if (body.has("noLcdFlash")) {
                        requireString(body, "noLcdFlash");
                        if (!jp.pirijuggler.fabric.ui.NoLcdFlash.isFlashName(body.get("noLcdFlash").getAsString()))
                            throw new IllegalArgumentException("noLcdFlash");
                    }
                    // Validate the packet completely before treating it as a harmless stale event.
                    if (!current.has("spinId") || !body.get("spinId").getAsString().equals(current.get("spinId").getAsString()))
                        return; // valid but stale stop from an older spin
                    JsonObject stops = requireObject(current, "displayStops");
                    String key = reel.toLowerCase(Locale.ROOT);
                    stops.addProperty(key, stop);
                    int bit = switch (reel) { case "LEFT" -> 1; case "CENTER" -> 2; case "RIGHT" -> 4; default -> 0; };
                    int mask = current.has("stoppedMask") ? current.get("stoppedMask").getAsInt() : 0;
                    current.addProperty("stoppedMask", mask | bit);
                    current.addProperty("lastStopReel", reel);
                    current.addProperty("lastStopDurationMs", body.get("durationMs").getAsInt());
                    if ((mask | bit) == 7) current.addProperty("spinning", false);
                    });
                    RemoteMachineViewState view = views.get(machineId);
                    if (view != null) view.applyStop(body, time.getAsLong());
                }
                case REMOTE_MACHINE_NOTICE -> {
                    mutate(machineId, current -> {
                    requireString(body, "lamp"); requireString(body, "pattern");
                    if (!Set.of("ON","OFF").contains(body.get("lamp").getAsString())) throw new IllegalArgumentException("lamp");
                    if (!Set.of("STEADY","FAST_BLINK_1S").contains(body.get("pattern").getAsString())) throw new IllegalArgumentException("pattern");
                    if (body.has("spinId") && current.has("spinId")
                            && !body.get("spinId").getAsString().equals(current.get("spinId").getAsString())) return;
                    current.addProperty("lampOn", "ON".equals(body.get("lamp").getAsString()));
                    current.addProperty("lampPattern", body.get("pattern").getAsString());
                    });
                    RemoteMachineViewState view = views.get(machineId);
                    if (view != null) view.applyNotice(body, time.getAsLong());
                }
                case REMOTE_MACHINE_BONUS -> {
                    mutate(machineId, current -> {
                    requireBoolean(body, "active");
                    boolean active = body.get("active").getAsBoolean();
                    if (active) {
                        requireString(body, "bonusType");
                        String type = body.get("bonusType").getAsString();
                        if (!Set.of("BIG","REG").contains(type)) throw new IllegalArgumentException("bonusType");
                        current.addProperty("bonusMode", type);
                        if (body.has("count")) {
                            requireNumber(body, "count");
                            long count = body.get("count").getAsLong();
                            if (count < 0) throw new IllegalArgumentException("count");
                            current.addProperty("bonusCount", count);
                        }
                    } else {
                        current.addProperty("bonusMode", "NONE");
                        if (body.has("finalCount")) current.addProperty("bonusCount", body.get("finalCount").getAsLong());
                    }
                    });
                    RemoteMachineViewState view = views.get(machineId);
                    if (view != null) view.applyBonus(body);
                    boolean active=body.get("active").getAsBoolean();
                    // REMOTE_MACHINE_BONUS carries presentation state only; audio is mirrored explicitly by REMOTE_MACHINE_SOUND.
                }
                case PACHINKO_EVENT -> {
                    requireNumber(body,"ballSequenceId");requireString(body,"side");requireString(body,"outcome");requireNumber(body,"startTime");
                    if(body.has("seed"))requireNumber(body,"seed");
                    mutate(machineId,current->{current.addProperty("pachinkoPresentation",body.get("side").getAsString());current.addProperty("pachinkoBallSequenceId",body.get("ballSequenceId").getAsLong());current.addProperty("pachinkoOutcome",body.get("outcome").getAsString());current.addProperty("pachinkoStartTime",body.get("startTime").getAsLong());if(body.has("seed"))current.addProperty("pachinkoSeed",body.get("seed").getAsLong());});
                    RemoteMachineViewState view=views.get(machineId);if(view!=null)view.applyPachinko(body,wallTimeMs.getAsLong());
                }
                case REMOTE_MACHINE_REMOVE -> {
                    machines.remove(machineId);
                    views.remove(machineId);
                    skillNotices.remove(machineId);
                    audioEvents.add(new AudioEvent(machineId,"REMOVE",null,0,1,0));
                }
                case REMOTE_MACHINE_SOUND -> {
                    String op;if(body.has("op")){requireString(body,"op");op=body.get("op").getAsString();}else op="PLAY";
                    if(!Set.of("PLAY","LOOP_START","LOOP_STOP","STOP_ALL").contains(op))throw new IllegalArgumentException("op");
                    String sound=null;if(body.has("sound")){requireString(body,"sound");sound=body.get("sound").getAsString();}
                    if("PLAY".equals(op)||"LOOP_START".equals(op)){
                        if(sound==null||sound.isBlank())throw new IllegalArgumentException("sound");
                    }
                    long delay=body.has("delayMs")?body.get("delayMs").getAsLong():0L;
                    if(body.has("atEpochMs")){requireNumber(body,"atEpochMs");long at=body.get("atEpochMs").getAsLong();if(at<0)throw new IllegalArgumentException("atEpochMs");delay=Math.max(0L,at-wallTimeMs.getAsLong());}
                    int count=body.has("count")?body.get("count").getAsInt():1;
                    long spacing=body.has("spacingMs")?body.get("spacingMs").getAsLong():0L;
                    if(delay<0||count<1||count>8||spacing<0)throw new IllegalArgumentException("audio timing");
                    if(!body.has("op")&&sound!=null){
                        sound=switch(sound){case "NOTICE"->"notice";case "TENPAI"->"tenpai";default->sound.toLowerCase(Locale.ROOT);};
                    }
                    RemoteMachineViewState view=views.get(machineId);if(view==null)break;
                    boolean accept=true;
                    if(body.has("skillChallengeSuccess")){
                        requireBoolean(body,"skillChallengeSuccess");requireString(body,"spinId");UUID.fromString(body.get("spinId").getAsString());
                        accept=body.get("skillChallengeSuccess").getAsBoolean()&&"SKILL_STOP".equals(view.machineType())
                                &&(view.spinId()==null||view.spinId().toString().equals(body.get("spinId").getAsString()))
                                &&skillNotices.computeIfAbsent(machineId,k->new SkillStopPresentation.NoticeGate()).accept(body.get("spinId").getAsString());
                    }
                    if(accept&&publicHallSoundAllowed(sound))soundEvents.add(new AudioEvent(machineId,op,sound,delay,count,spacing));
                }
                default -> { }
            }
        } catch (RuntimeException malformed) {
            if (machineId != null) {
                machines.remove(machineId);
                views.remove(machineId);
            }
        }
    }

    public JsonObject machine(int machineId) {
        JsonObject value = machines.get(machineId);
        return value == null ? null : value.deepCopy();
    }

    public Map<Integer, JsonObject> snapshot() {
        Map<Integer, JsonObject> copy = new LinkedHashMap<>();
        machines.entrySet().stream().sorted(Map.Entry.comparingByKey())
                .forEach(entry -> copy.put(entry.getKey(), entry.getValue().deepCopy()));
        return Collections.unmodifiableMap(copy);
    }

    public List<RemoteMachineViewState> viewSnapshot() {
        return List.copyOf(views.values());
    }

    /** Live read-only view for the single render callback; avoids a collection copy every frame. */
    public Iterable<RemoteMachineViewState> liveViews() { return liveViews; }

    public RemoteMachineViewState view(int machineId) {
        return views.get(machineId);
    }
    public Map<Integer,RemoteMachineViewState> viewsSnapshot(){return Map.copyOf(views);}
    public void forEachView(java.util.function.BiConsumer<Integer,RemoteMachineViewState> consumer){views.forEach(consumer);}
    public Integer pollSkillSuccessSound(){Integer value=skillSuccessSound;skillSuccessSound=null;return value;}
    public AudioEvent pollAudioEvent(){AudioEvent e=soundEvents.poll();return e!=null?e:audioEvents.poll();}

    static boolean publicHallSoundAllowed(String sound){
        if(sound==null)return true;
        String normalized=sound.toLowerCase(Locale.ROOT);
        return !"error".equals(normalized)&&!"juggler_god_error".equals(normalized);
    }

    public void reset() {
        machines.clear();
        views.clear();
        skillNotices.clear();
        audioEvents.clear();
        soundEvents.clear();skillSuccessSound=null;
    }

    private void applySnapshot(int machineId, JsonObject body) {
        requireString(body, "world"); UUID.fromString(body.get("world").getAsString());
        requireString(body, "worldName");
        requireNumber(body, "x"); requireNumber(body, "y"); requireNumber(body, "z");
        requireString(body, "facing");
        if (!Set.of("NORTH","SOUTH","EAST","WEST","UP","DOWN").contains(body.get("facing").getAsString()))
            throw new IllegalArgumentException("facing");
        if (!body.has("machineType")) body.addProperty("machineType", "JUGGLER");
        requireString(body, "machineType");
        if (!Set.of("JUGGLER","JUGGLER_GOD","JUGGLER_GOD_EXTREME","OKIDOKI","GOD","DISC","SKILL_STOP","PACHINKO","HYPER_DOG","NO_LCD").contains(body.get("machineType").getAsString()))
            throw new IllegalArgumentException("machineType");
        if("SKILL_STOP".equals(body.get("machineType").getAsString()))SkillStopPresentation.read(body);
        if("NO_LCD".equals(body.get("machineType").getAsString())){
            jp.pirijuggler.common.protocol.NoLcdPresentation.read(body);
            if(body.has("noLcdReverseStartMs")){
                requireNumber(body,"noLcdReverseStartMs");
                if(body.get("noLcdReverseStartMs").getAsLong()<0)
                    throw new IllegalArgumentException("noLcdReverseStartMs");
            }
            if(body.has("noLcdReverseEntry"))requireBoolean(body,"noLcdReverseEntry");
            if(body.has("noLcdReversePhase")){
                requireString(body,"noLcdReversePhase");
                if(!Set.of("OMEN_WEAK","OMEN_STRONG","AT_RED","AT_BLUE")
                        .contains(body.get("noLcdReversePhase").getAsString()))
                    throw new IllegalArgumentException("noLcdReversePhase");
            }
        }
        requireBoolean(body, "enabled"); requireBoolean(body, "occupied");
        requireString(body, "gameState");
        if(body.has("godFreeze"))requireBoolean(body,"godFreeze");
        if(body.has("godPresentationStartMs")){
            requireNumber(body,"godPresentationStartMs");
            if(body.get("godPresentationStartMs").getAsLong()<0)throw new IllegalArgumentException("godPresentationStartMs");
        }
        JsonObject stops = requireObject(body, "displayStops");
        validateStop(stops, "left"); validateStop(stops, "center"); validateStop(stops, "right");
        requireNumber(body, "stoppedMask");
        int stoppedMask = body.get("stoppedMask").getAsInt();
        if (stoppedMask < 0 || stoppedMask > 7) throw new IllegalArgumentException("stoppedMask");
        requireBoolean(body, "lampOn");
        requireNumber(body, "credit"); requireNumber(body, "pay"); requireNumber(body, "bonusCount");
        requireNumber(body, "totalGames"); requireNumber(body, "bigCount"); requireNumber(body, "regCount");
        if (body.get("totalGames").getAsLong() < 0 || body.get("bigCount").getAsLong() < 0 || body.get("regCount").getAsLong() < 0)
            throw new IllegalArgumentException("dataLamp");
        if("HYPER_DOG".equals(body.get("machineType").getAsString())){
            for(String field:List.of("atFirstHits","czAttempts","upperEntries")){
                requireNumber(body,field);
                if(body.get(field).getAsLong()<0)throw new IllegalArgumentException("hyperDogDataLamp");
            }
        }
        requireString(body, "bonusMode");
        if (!Set.of("NONE","BIG","REG").contains(body.get("bonusMode").getAsString()))
            throw new IllegalArgumentException("bonusMode");
        requireBoolean(body, "spinning");
        if (body.get("spinning").getAsBoolean()) {
            requireString(body, "spinId"); UUID.fromString(body.get("spinId").getAsString());
            requireString(body, "animation");
            ReelMotion.Profile.valueOf(body.get("animation").getAsString());
            JsonObject phase = requireObject(body, "startPhase");
            requireNumber(phase, "left"); requireNumber(phase, "center"); requireNumber(phase, "right");
        }
        machines.put(machineId, body.deepCopy());
    }

    private void mutate(int machineId, java.util.function.Consumer<JsonObject> mutation) {
        JsonObject current = machines.get(machineId);
        if (current == null) return; // Wait for the next authoritative snapshot.
        mutation.accept(current);
    }

    private static Integer safeMachineId(JsonObject body) {
        try {
            return body.has("machineId") && body.get("machineId").isJsonPrimitive()
                    && body.getAsJsonPrimitive("machineId").isNumber()
                    ? body.get("machineId").getAsBigDecimal().intValueExact() : null;
        } catch (RuntimeException invalid) {
            return null;
        }
    }

    private static void validateStop(JsonObject object, String name) {
        requireNumber(object, name);
        int value = object.get(name).getAsInt();
        if (value < 0 || value >= 21) throw new IllegalArgumentException(name);
    }

    private static JsonObject requireObject(JsonObject object, String name) {
        if (!object.has(name) || !object.get(name).isJsonObject()) throw new IllegalArgumentException(name);
        return object.getAsJsonObject(name);
    }
    private static void requireString(JsonObject object, String name) {
        if (!object.has(name) || !object.get(name).isJsonPrimitive() || !object.getAsJsonPrimitive(name).isString())
            throw new IllegalArgumentException(name);
    }
    private static void requireNumber(JsonObject object, String name) {
        if (!object.has(name) || !object.get(name).isJsonPrimitive() || !object.getAsJsonPrimitive(name).isNumber())
            throw new IllegalArgumentException(name);
    }
    private static void requireBoolean(JsonObject object, String name) {
        if (!object.has(name) || !object.get(name).isJsonPrimitive() || !object.getAsJsonPrimitive(name).isBoolean())
            throw new IllegalArgumentException(name);
    }
}
