package jp.pirijuggler.fabric.network;

import com.google.gson.JsonObject;
import jp.pirijuggler.common.reel.ReelMotion;
import jp.pirijuggler.common.protocol.SkillStopPresentation;
import jp.pirijuggler.common.protocol.NoLcdPresentation;
import jp.pirijuggler.fabric.ui.NoLcdChanceLamp;
import jp.pirijuggler.fabric.ui.NoLcdFlash;
import jp.pirijuggler.fabric.ui.NoLcdReverseMotion;

import java.util.Locale;
import java.util.Set;
import java.util.UUID;

/**
 * Typed, public-only remote machine state used by Phase13 world rendering.
 * Mutations are package-private so only the validated remote registry can update it.
 */
public final class RemoteMachineViewState {
    private record StopMotion(double from, double target, int finalStop, long at, long durationNanos) {}

    private final int machineId;
    private UUID world;
    private String worldName;
    private String dimension;
    private int x, y, z;
    private String facing;
    private String machineType = "JUGGLER";
    private boolean enabled, occupied, godFreeze, godFirstBigAudio;
    private long godFreezeAt=Long.MIN_VALUE,godPresentationAt=Long.MIN_VALUE;
    private final double[] godPresentationStart={0,0,0};
    private static final long GOD_PRESENTATION_SPIN_NANOS=12_700_000_000L;
    private static final long GOD_PRESENTATION_START_DELAY_NANOS=400_000_000L;
    private static final double GOD_PRESENTATION_TARGET=3.0;
    private String gameState;
    private final int[] displayStops = new int[3];
    private final double[] startPhases = new double[3];
    private final StopMotion[] stops = new StopMotion[3];
    private int stoppedMask;
    private boolean lampOn, lampBlink;
    private String settingHintColor="OFF";
    private long lampChangedAt;
    private long credit, pay, bonusCount;
    private long totalGames, bigCount, regCount;
    private long atFirstHits,czAttempts,upperEntries;
    private long rushCount,hyperCount;
    private String bonusMode;
    private boolean spinning;
    private boolean noLcdReverseCorrected;
    private final double[] noLcdReverseOffsets = new double[3];
    // Presentation shown on the cabinet. During a reverse announcement the
    // authoritative phase already names the result; the displayed phase,
    // remaining count and blue-stock icon stay on the pre-spin values
    // until the reels visually stop, so the answer is not readable
    // 700 ms early.
    private NoLcdPresentation displayedNoLcd = NoLcdPresentation.EMPTY;
    private boolean displayedLampOn;
    private long noLcdRevealAt = Long.MIN_VALUE;
    private long noLcdLampBlinkAt=Long.MIN_VALUE;
    // NO_LCD eye-stop judgement flash per reel (colour name from the
    // remote stop packet, blinking from the visual landing).
    private final String[] noLcdFlash = new String[3];
    private final long[] noLcdFlashAt = {Long.MIN_VALUE, Long.MIN_VALUE, Long.MIN_VALUE};
    private UUID spinId;
    private ReelMotion.Profile profile = ReelMotion.Profile.NORMAL;
    private long spinAt;
    private SkillStopPresentation skill=SkillStopPresentation.EMPTY;
    private NoLcdPresentation noLcd=NoLcdPresentation.EMPTY;
    private long pachinkoBallSequenceId,pachinkoSeed,pachinkoStartTime;
    private String pachinkoSide="IDLE",pachinkoOutcome="OUT";

    private RemoteMachineViewState(int machineId) {
        this.machineId = machineId;
    }

    static RemoteMachineViewState fromSnapshot(int machineId, JsonObject body, long now,long wallNowMs) {
        RemoteMachineViewState state = new RemoteMachineViewState(machineId);
        state.world = UUID.fromString(body.get("world").getAsString());
        state.worldName = body.get("worldName").getAsString();
        state.dimension = body.has("dimension") ? body.get("dimension").getAsString() : "";
        state.x = body.get("x").getAsInt();
        state.y = body.get("y").getAsInt();
        state.z = body.get("z").getAsInt();
        state.facing = body.get("facing").getAsString();
        state.machineType = body.has("machineType") ? body.get("machineType").getAsString() : "JUGGLER";
        if("SKILL_STOP".equals(state.machineType))state.skill=SkillStopPresentation.read(body);
        if("NO_LCD".equals(state.machineType)){state.noLcd=NoLcdPresentation.read(body);state.displayedNoLcd=state.noLcd;}
        state.enabled = body.get("enabled").getAsBoolean();
        state.occupied = body.get("occupied").getAsBoolean();
        state.gameState = body.get("gameState").getAsString();
        state.godFreeze = body.has("godFreeze") && body.get("godFreeze").getAsBoolean();
        state.godFirstBigAudio = body.has("godFirstBigAudio") && body.get("godFirstBigAudio").getAsBoolean();
        state.godFreezeAt = state.godFreeze ? now-165_000_000L : Long.MIN_VALUE;
        JsonObject ds = body.getAsJsonObject("displayStops");
        state.displayStops[0] = ds.get("left").getAsInt();
        state.displayStops[1] = ds.get("center").getAsInt();
        state.displayStops[2] = ds.get("right").getAsInt();
        long presentationEpoch=body.has("godPresentationStartMs")?body.get("godPresentationStartMs").getAsLong():0L;
        if(presentationEpoch>0){
            state.godPresentationStart[0]=state.displayStops[0];
            state.godPresentationStart[1]=state.displayStops[1];
            state.godPresentationStart[2]=state.displayStops[2];
            long elapsedMs=Math.max(0L,wallNowMs-presentationEpoch);
            state.godPresentationAt=now-elapsedMs*1_000_000L;
        }
        state.stoppedMask = body.get("stoppedMask").getAsInt();
        state.lampOn = body.get("lampOn").getAsBoolean();
        state.settingHintColor=body.has("settingHintColor")?body.get("settingHintColor").getAsString():"OFF";
        state.lampBlink = false;
        state.lampChangedAt = now;
        state.credit = body.get("credit").getAsLong();
        state.pay = body.get("pay").getAsLong();
        state.totalGames = body.get("totalGames").getAsLong();
        state.bigCount = body.get("bigCount").getAsLong();
        state.regCount = body.get("regCount").getAsLong();
        if("HYPER_DOG".equals(state.machineType)){
            state.atFirstHits=body.get("atFirstHits").getAsLong();
            state.czAttempts=body.get("czAttempts").getAsLong();
            state.upperEntries=body.get("upperEntries").getAsLong();
            state.rushCount=body.has("rushCount")?body.get("rushCount").getAsLong():0;
            state.hyperCount=body.has("hyperCount")?body.get("hyperCount").getAsLong():0;
        }
        state.bonusCount = body.get("bonusCount").getAsLong();
        state.bonusMode = body.get("bonusMode").getAsString();
        state.spinning = body.get("spinning").getAsBoolean();
        if("PACHINKO".equals(state.machineType)&&body.has("pachinkoBallSequenceId")){
            state.pachinkoBallSequenceId=body.get("pachinkoBallSequenceId").getAsLong();state.pachinkoSide=body.has("pachinkoPresentation")?body.get("pachinkoPresentation").getAsString():"IDLE";state.pachinkoOutcome=body.has("pachinkoOutcome")?body.get("pachinkoOutcome").getAsString():"OUT";state.pachinkoStartTime=body.has("pachinkoStartTime")?body.get("pachinkoStartTime").getAsLong():0L;state.pachinkoSeed=body.has("pachinkoSeed")?body.get("pachinkoSeed").getAsLong():0L;
        }
        if (state.spinning) {
            state.spinId = UUID.fromString(body.get("spinId").getAsString());
            state.profile = ReelMotion.Profile.valueOf(body.get("animation").getAsString());
            JsonObject phase = body.getAsJsonObject("startPhase");
            state.startPhases[0] = phase.get("left").getAsDouble();
            state.startPhases[1] = phase.get("center").getAsDouble();
            state.startPhases[2] = phase.get("right").getAsDouble();
            state.spinAt = now;
            for (int reel = 0; reel < 3; reel++) {
                if ((state.stoppedMask & (1 << reel)) != 0) {
                    state.stops[reel] = new StopMotion(state.displayStops[reel], state.displayStops[reel],
                            state.displayStops[reel], now, 0);
                }
            }
        } else {
            for (int reel = 0; reel < 3; reel++) state.startPhases[reel] = state.displayStops[reel];
        }
        state.restoreNoLcdReverseFromSnapshot(body, now, wallNowMs);
        return state;
    }

    void applySpin(JsonObject body, long now) {
        // Phase tracked before this spin: omen entry is the only NO_LCD
        // reverse spin starting from NORMAL (see NoLcdChanceLamp).
        String phaseBeforeSpin=noLcd.phase();
        int[] restBeforeSpin = displayStops.clone();
        NoLcdPresentation displayedBeforeSpin = displayedNoLcd;
        if("SKILL_STOP".equals(machineType))skill=SkillStopPresentation.read(body);
        if("NO_LCD".equals(machineType))noLcd=NoLcdPresentation.read(body);
        spinId = UUID.fromString(body.get("spinId").getAsString());
        profile = ReelMotion.Profile.valueOf(body.get("animation").getAsString());
        JsonObject phase = body.getAsJsonObject("startPhase");
        startPhases[0] = phase.get("left").getAsDouble();
        startPhases[1] = phase.get("center").getAsDouble();
        startPhases[2] = phase.get("right").getAsDouble();
        stoppedMask = body.has("stoppedMask") ? body.get("stoppedMask").getAsInt() : 0;
        if (body.has("displayStops") && body.get("displayStops").isJsonObject()) {
            JsonObject ds = body.getAsJsonObject("displayStops");
            displayStops[0] = ds.get("left").getAsInt();
            displayStops[1] = ds.get("center").getAsInt();
            displayStops[2] = ds.get("right").getAsInt();
        }
        for (int reel = 0; reel < 3; reel++) {
            stops[reel] = (stoppedMask & (1 << reel)) != 0
                    ? new StopMotion(displayStops[reel], displayStops[reel], displayStops[reel], now, 0)
                    : null;
        }
        noLcdLampBlinkAt = "NO_LCD".equals(machineType)
                && NoLcdChanceLamp.isOmenEntryReverse(phaseBeforeSpin,
                        profile == ReelMotion.Profile.REVERSE_FAST)
                ? now : Long.MIN_VALUE;
        // NO_LCD reverse announcement: same client display correction as
        // the seated player, so spectators do not see the alignment jump.
        // The real server packet for these spins already carries
        // stoppedMask=7 and the aligned displayStops (the spin is finished
        // in the lever transition); the visual state must nevertheless run
        // the 700 ms reverse trajectory and stop all reels together, so
        // the pre-set stopped motions are cleared and the visual mask
        // restarts at 0 until the automatic stop packets land.
        noLcdReverseCorrected = false;
        java.util.Arrays.fill(noLcdReverseOffsets, 0.0);
        displayedNoLcd = noLcd;
        noLcdRevealAt = Long.MIN_VALUE;
        if ("NO_LCD".equals(machineType) && profile == ReelMotion.Profile.REVERSE_FAST) {
            int[] targets = NoLcdReverseMotion.targetsForPhase(noLcd.phase());
            if (targets != null) {
                for (int reel = 0; reel < 3; reel++) {
                    startPhases[reel] = NoLcdReverseMotion.correctedStart(targets[reel]);
                    noLcdReverseOffsets[reel] =
                            NoLcdReverseMotion.startOffset(restBeforeSpin[reel], targets[reel]);
                    stops[reel] = null;
                }
                stoppedMask = 0;
                noLcdReverseCorrected = true;
                displayedNoLcd = displayedBeforeSpin;
                displayedLampOn = lampOn;
                noLcdRevealAt = now + 700_000_000L;
            }
        }
        java.util.Arrays.fill(noLcdFlash, null);
        java.util.Arrays.fill(noLcdFlashAt, Long.MIN_VALUE);
        spinAt = now;
        spinning = stoppedMask != 7;
        godFreeze = body.has("godFreeze") && body.get("godFreeze").getAsBoolean();
        godFreezeAt = godFreeze ? now : Long.MIN_VALUE;
    }

    void applyStop(JsonObject body, long now) {
        UUID packetSpin = UUID.fromString(body.get("spinId").getAsString());
        if (spinId == null || !spinId.equals(packetSpin)) return;
        int reel = switch (body.get("reel").getAsString()) {
            case "LEFT" -> 0;
            case "CENTER" -> 1;
            case "RIGHT" -> 2;
            default -> throw new IllegalArgumentException("reel");
        };
        int target = body.get("stopIndex").getAsInt();
        int requestedMs = body.get("durationMs").getAsInt();
        double from = phase(reel, now);
        // Reverse-spin announcements stop all reels simultaneously: snap
        // instead of sliding, matching the seated player's display.
        boolean automatic = body.has("automatic") && body.get("automatic").getAsBoolean();
        // An automatic stop can reach a spectator slightly before the
        // local 700 ms trajectory ends (the spin packet was delayed in
        // transit). Glide the remaining distance over the remaining time
        // instead of snapping to the alignment early.
        long reverseRemaining = automatic && noLcdReverseCorrected
                ? spinAt + 700_000_000L - now : 0L;
        double endpoint;
        int visualMs;
        if (reverseRemaining > 0) {
            double diff = ReelMotion.wrap(target - from);
            endpoint = from + (diff > 10.5 ? diff - 21.0 : diff);
            visualMs = (int) Math.ceil(reverseRemaining / 1_000_000.0);
        } else {
            endpoint = automatic ? target : ReelMotion.normalStopEndpoint(from, target);
            visualMs = automatic ? 0 : ReelMotion.visualDurationMs(from, endpoint, requestedMs);
        }
        stops[reel] = new StopMotion(from, endpoint, target, now, visualMs * 1_000_000L);
        if ("NO_LCD".equals(machineType) && body.has("noLcdFlash")
                && NoLcdFlash.isFlashName(body.get("noLcdFlash").getAsString())) {
            noLcdFlash[reel] = body.get("noLcdFlash").getAsString();
            noLcdFlashAt[reel] = Math.max(now, now + visualMs * 1_000_000L);
        }
        displayStops[reel] = target;
        stoppedMask |= 1 << reel;
        if (stoppedMask == 7) spinning = false;
    }

    void applyNotice(JsonObject body, long now) {
        if (body.has("spinId") && spinId != null && !spinId.toString().equals(body.get("spinId").getAsString())) return;
        lampOn = "ON".equals(body.get("lamp").getAsString());
        lampBlink = "FAST_BLINK_1S".equals(body.get("pattern").getAsString());
        lampChangedAt = now;
    }

    void applyPachinko(JsonObject body,long wallNowMs) {
        long sequence=body.get("ballSequenceId").getAsLong();if(sequence<pachinkoBallSequenceId)return;
        pachinkoBallSequenceId=sequence;pachinkoSide=body.get("side").getAsString();pachinkoOutcome=body.get("outcome").getAsString();pachinkoStartTime=body.get("startTime").getAsLong();pachinkoSeed=body.has("seed")?body.get("seed").getAsLong():0L;
    }

    void applyBonus(JsonObject body) {
        boolean active = body.get("active").getAsBoolean();
        if (active) {
            String type = body.get("bonusType").getAsString();
            godFirstBigAudio=body.has("godFirstBigAudio")&&body.get("godFirstBigAudio").getAsBoolean();
            if (!Set.of("BIG", "REG").contains(type)) throw new IllegalArgumentException("bonusType");
            bonusMode = type;
            if (body.has("count")) bonusCount = body.get("count").getAsLong();
        } else {
            bonusMode = "NONE";
            godFirstBigAudio=false;
            if (body.has("finalCount")) bonusCount = body.get("finalCount").getAsLong();
        }
    }

    public double phase(int reel, long now) {
        if (reel < 0 || reel > 2) throw new IllegalArgumentException("reel");
        if(!spinning&&godPresentationAt!=Long.MIN_VALUE)return godPresentationPhase(reel,now);
        StopMotion stop = stops[reel];
        if (stop != null) {
            if (stop.durationNanos == 0) return stop.finalStop;
            double t = Math.min(1.0, Math.max(0.0, (now - stop.at) / (double) stop.durationNanos));
            if (t >= 1.0) return stop.finalStop;
            return ReelMotion.wrap(stop.from + (stop.target - stop.from) * t);
        }
        // A snapshot restored/inherited inside the reverse window carries
        // spinning=false with the aligned stops; the corrected trajectory
        // still governs until 700 ms, then clamps onto the alignment.
        if (!spinning && !noLcdReverseCorrected) return displayStops[reel];
        double seconds = (now - spinAt) / 1_000_000_000.0;
        if (noLcdReverseCorrected) {
            int[] targets = NoLcdReverseMotion.targetsForPhase(noLcd.phase());
            if (targets != null)
                return NoLcdReverseMotion.phaseAt(targets[reel], seconds, noLcdReverseOffsets[reel]);
            seconds = Math.min(seconds, NoLcdReverseMotion.STOP_SECONDS);
        }
        return ReelMotion.wrap(startPhases[reel] + ReelMotion.delta(profile, seconds));
    }

    private double godPresentationPhase(int reel,long now){
        long elapsed=Math.max(0L,now-godPresentationAt);
        double start=godPresentationStart[reel];
        if(elapsed<=GOD_PRESENTATION_START_DELAY_NANOS)return ReelMotion.wrap(start);
        if(elapsed>=GOD_PRESENTATION_SPIN_NANOS)return GOD_PRESENTATION_TARGET;
        double target=GOD_PRESENTATION_TARGET;
        while(target<=start)target+=21.0;
        target+=42.0;
        double t=(elapsed-GOD_PRESENTATION_START_DELAY_NANOS)/(double)(GOD_PRESENTATION_SPIN_NANOS-GOD_PRESENTATION_START_DELAY_NANOS);
        double eased=Math.sin(t*Math.PI/2.0);
        return ReelMotion.wrap(start+(target-start)*eased);
    }

    /**
     * A NO_LCD reverse announcement finishes on the server in the lever
     * transition, so a snapshot taken inside its 700 ms window carries the
     * aligned displayStops with spinning=false. Without reconstruction a
     * spectator joining or refreshing in that window sees the reels jump
     * straight to the alignment. The snapshot carries the presentation
     * start time, alignment phase and omen-entry flag; replay the same
     * corrected REVERSE_FAST trajectory (and entry blink) the owner sees,
     * offset by the elapsed wall time. Outside the window, or without the
     * fields (older server), the snapshot stands as-is.
     */
    private void restoreNoLcdReverseFromSnapshot(JsonObject body, long now, long wallNowMs) {
        if (!"NO_LCD".equals(machineType) || spinning || stoppedMask != 7) return;
        if (!body.has("noLcdReverseStartMs") || !body.has("noLcdReversePhase")) return;
        long elapsedMs = wallNowMs - body.get("noLcdReverseStartMs").getAsLong();
        if (elapsedMs < 0 || elapsedMs >= 700) return;
        int[] targets = NoLcdReverseMotion.targetsForPhase(
                body.get("noLcdReversePhase").getAsString());
        if (targets == null) return;
        for (int reel = 0; reel < 3; reel++)
            if (displayStops[reel] != targets[reel]) return;
        profile = ReelMotion.Profile.REVERSE_FAST;
        spinAt = now - elapsedMs * 1_000_000L;
        for (int reel = 0; reel < 3; reel++) {
            startPhases[reel] = NoLcdReverseMotion.correctedStart(targets[reel]);
            stops[reel] = null;
        }
        noLcdReverseCorrected = true;
        // Keep showing the pre-spin presentation (blue-7 icon and chance
        // lamp) until the alignment lands; the snapshot itself already
        // carries the post-transition values.
        if (body.has("noLcdReverseDisplayedPhase")) {
            displayedNoLcd = new NoLcdPresentation(
                    body.get("noLcdReverseDisplayedPhase").getAsString(),
                    body.has("noLcdReverseDisplayedRemaining")
                            ? body.get("noLcdReverseDisplayedRemaining").getAsInt() : 0,
                    body.has("noLcdReverseDisplayedBlueStockLamp")
                            && body.get("noLcdReverseDisplayedBlueStockLamp").getAsBoolean());
            displayedLampOn = body.has("noLcdReverseDisplayedLampOn")
                    && body.get("noLcdReverseDisplayedLampOn").getAsBoolean();
            noLcdRevealAt = spinAt + 700_000_000L;
        }
        if (body.has("noLcdReverseEntry") && body.get("noLcdReverseEntry").getAsBoolean()) {
            noLcdLampBlinkAt = spinAt;
            if (!body.has("noLcdReverseDisplayedPhase")) {
                // Older server without displayed fields: entry spins start
                // from NORMAL; keep showing it until the alignment lands.
                displayedNoLcd = NoLcdPresentation.EMPTY;
                displayedLampOn = false;
                noLcdRevealAt = spinAt + 700_000_000L;
            }
        }
    }

    /**
     * A snapshot replaces the whole view and can arrive inside the
     * 700 ms reverse spin. Carry the in-flight corrected trajectory and
     * the omen-entry blink window over so spectators keep seeing the
     * same reverse spin instead of snapping to the aligned stops the
     * snapshot carries. Only when the snapshot still shows that same
     * alignment as the final stops; anything else stands as-is. The
     * snapshot lamp state takes over as soon as the blink window ends.
     */
    void inheritNoLcdReverse(RemoteMachineViewState previous, long now) {
        if (previous == null || !"NO_LCD".equals(machineType)) return;
        if (previous.noLcdLampBlinkAt != Long.MIN_VALUE
                && NoLcdChanceLamp.blinkActive(now - previous.noLcdLampBlinkAt))
            noLcdLampBlinkAt = previous.noLcdLampBlinkAt;
        if (!previous.noLcdReverseCorrected || spinning || stoppedMask != 7) return;
        long elapsed = now - previous.spinAt;
        if (elapsed < 0 || elapsed >= 700_000_000L) return;
        int[] targets = NoLcdReverseMotion.targetsForPhase(noLcd.phase());
        if (targets == null) return;
        for (int reel = 0; reel < 3; reel++)
            if (displayStops[reel] != targets[reel]) return;
        profile = ReelMotion.Profile.REVERSE_FAST;
        spinId = previous.spinId;
        spinAt = previous.spinAt;
        displayedNoLcd = previous.displayedNoLcd;
        displayedLampOn = previous.displayedLampOn;
        noLcdRevealAt = previous.noLcdRevealAt;
        System.arraycopy(previous.noLcdReverseOffsets, 0, noLcdReverseOffsets, 0, 3);
        System.arraycopy(previous.startPhases, 0, startPhases, 0, 3);
        for (int reel = 0; reel < 3; reel++) stops[reel] = null;
        noLcdReverseCorrected = true;
    }

    public boolean lampVisible(long now) {
        if ("NO_LCD".equals(machineType)) {
            // Blink only during the omen-entry reverse spin; afterwards
            // follow the server lamp state steadily (held bonus = on,
            // otherwise off), ignoring any notice blink pattern.
            if (noLcdLampBlinkAt != Long.MIN_VALUE) {
                long elapsed = now - noLcdLampBlinkAt;
                if (NoLcdChanceLamp.blinkActive(elapsed))
                    return NoLcdChanceLamp.blinkVisible(elapsed);
            }
            if (noLcdRevealAt != Long.MIN_VALUE && now < noLcdRevealAt)
                return displayedLampOn;
            return lampOn;
        }
        if (!lampOn) return false;
        long elapsed = Math.max(0, now - lampChangedAt);
        return !lampBlink || elapsed >= 1_000_000_000L || (elapsed / 100_000_000L) % 2 == 0;
    }

    public String settingHintColor(){return settingHintColor;}
    public int machineId() { return machineId; }
    public UUID world() { return world; }
    public String worldName() { return worldName; }
    public String dimension() { return dimension; }
    public int x() { return x; }
    public int y() { return y; }
    public int z() { return z; }
    public String facing() { return facing; }
    public String machineType() { return machineType; }
    public boolean enabled() { return enabled; }
    public boolean occupied() { return occupied; }
    public String gameState() { return gameState; }
    public int stoppedMask() { return stoppedMask; }
    public long credit() { return credit; }
    public long pay() { return pay; }
    public long bonusCount() { return bonusCount; }
    public int skillRemaining(){return skill.remaining();}
    private NoLcdPresentation shownNoLcd(long now){
        return noLcdRevealAt!=Long.MIN_VALUE&&now<noLcdRevealAt?displayedNoLcd:noLcd;
    }
    public String noLcdPhase(){return shownNoLcd(System.nanoTime()).phase();}
    public int noLcdRemaining(){return shownNoLcd(System.nanoTime()).remaining();}
    public boolean noLcdBlueStockLamp(){return shownNoLcd(System.nanoTime()).blueStockLamp();}
    /** Eye-stop flash background colour for a reel, or 0 when not blinking. */
    public int noLcdFlashColor(int reel, long now) {
        if (reel < 0 || reel > 2 || noLcdFlashAt[reel] == Long.MIN_VALUE) return 0;
        return NoLcdFlash.colorAt(noLcdFlash[reel], now - noLcdFlashAt[reel]);
    }
    /** Reel background with the omen tint; the eye-stop flash wins. */
    public int noLcdReelBackground(int reel, long now, int base) {
        return jp.pirijuggler.fabric.ui.NoLcdOmenTint.reelBackground(
                shownNoLcd(now).phase(), base, noLcdFlashColor(reel, now));
    }
    String noLcdPhaseAt(long now){return shownNoLcd(now).phase();}
    boolean noLcdBlueStockLampAt(long now){return shownNoLcd(now).blueStockLamp();}
    public String skillChallenge(){return skill.target().name();}
    public String skillChallengeTexture(){return "SKILL_STOP".equals(machineType)?skill.target().texture():null;}
    public long totalGames() { return totalGames; }
    public long bigCount() { return bigCount; }
    public long regCount() { return regCount; }
    public long atFirstHits(){return atFirstHits;}
    public long czAttempts(){return czAttempts;}
    public long upperEntries(){return upperEntries;}
    public long rushCount(){return rushCount;}
    public long hyperCount(){return hyperCount;}
    public String bonusMode() { return bonusMode; }
    public boolean spinning() { return spinning; }
    public boolean godFreeze() { return godFreeze; }
    public boolean godFirstBigAudio(){return godFirstBigAudio;}
    public long godFreezeElapsedMillis(long now) {
        return !godFreeze||godFreezeAt==Long.MIN_VALUE?-1L:Math.max(0L,(now-godFreezeAt)/1_000_000L);
    }
    public boolean godRevealed(int reel,long now) {
        if(!godFreeze||reel<0||reel>2)return false;
        if(!spinning&&stoppedMask==7)return true;
        if((stoppedMask&(1<<reel))==0)return false;
        StopMotion stop=stops[reel];
        return stop==null||now>=stop.at+stop.durationNanos;
    }
    public UUID spinId() { return spinId; }
    public long pachinkoBallSequenceId(){return pachinkoBallSequenceId;}
    public long pachinkoSeed(){return pachinkoSeed;}
    public long pachinkoStartTime(){return pachinkoStartTime;}
    public String pachinkoSide(){return pachinkoSide;}
    public String pachinkoOutcome(){return pachinkoOutcome;}

    public int displayStop(int reel) {
        if (reel < 0 || reel > 2) throw new IllegalArgumentException("reel");
        return displayStops[reel];
    }

    @Override public String toString() {
        return "RemoteMachineViewState{" + machineId + " " + worldName + " "
                + x + "," + y + "," + z + " " + facing.toUpperCase(Locale.ROOT) + "}";
    }
}
