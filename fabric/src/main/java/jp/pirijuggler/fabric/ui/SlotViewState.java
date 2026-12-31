package jp.pirijuggler.fabric.ui;

import com.google.gson.*;
import jp.pirijuggler.common.protocol.*;
import java.util.*;
import java.util.function.LongSupplier;
import jp.pirijuggler.common.reel.ReelMotion;
import jp.pirijuggler.common.reel.GodReelStrip;

/** Public packets only; visual interpolation never computes a winning result. */
public final class SlotViewState {
    private static final long MIN_GAME_INTERVAL_NANOS=2_000_000_000L;
    private static final long GOD_FREEZE_INPUT_LOCK_NANOS=1_200_000_000L;
    private static final long GOD_IMPACT_NANOS=900_000_000L;
    private static final long GOD_PRESENTATION_SPIN_NANOS=12_700_000_000L;
    private static final long GOD_PRESENTATION_START_DELAY_NANOS=400_000_000L;
    private static final long GOD_PRESENTATION_LOCK_NANOS=15_000_000_000L;
    private static final double GOD_PRESENTATION_TARGET=3.0;
    private final LongSupplier time,wallTimeMs;
    private final double[] starts=new double[3],rest=new double[3];
    private final Stop[] stops=new Stop[3];
    private final Press[] presses=new Press[3];
    private record Stop(double from,double target,long at,long duration) {}
    private record Press(int pressedIndex,int stopIndex,long at,double phase) {}
    private UUID session,spin;private int machine;private String machineType="JUGGLER";private long spinAt,noticeAt,nextGameAt;private String animation="NORMAL";private int stopEnableAfterMs;
    private long godFreezeAt=Long.MIN_VALUE,godImpactAt=Long.MIN_VALUE,godPresentationAt=Long.MIN_VALUE,godPresentationStartEpochMs=0;
    private boolean spinning,notice,blink,godFreeze,noLcdReverseCorrected;
    private final double[] noLcdReverseOffsets=new double[3];
    // NO_LCD eye-stop judgement flash per reel: colour name from the
    // REEL_STOP packet and the visual landing time it starts blinking.
    private final String[] noLcdFlash=new String[3];
    private final long[] noLcdFlashAt={Long.MIN_VALUE,Long.MIN_VALUE,Long.MIN_VALUE};
    // Cabinet display during a reverse announcement: the authoritative
    // presentation already names the result at SPIN_START, so the phase
    // label, remaining count and blue-stock icon keep showing the
    // pre-spin values until the reels visually stop.
    private NoLcdPresentation displayedNoLcd=NoLcdPresentation.EMPTY;
    private long noLcdRevealAt=Long.MIN_VALUE;
    // A final PUBLIC_STATE that arrives before the visual stop completes
    // is held until the reels land, so credit/pay/phase do not change
    // ahead of the picture.
    private JsonObject pendingPublicState;private long pendingPublicApplyAt,pendingPublicDeadline;private long noLcdLampBlinkAt=Long.MIN_VALUE;private final boolean[] godRevealed=new boolean[3];private final double[] godPresentationStart={0,0,0};private final long[] godRevealAt={Long.MIN_VALUE,Long.MIN_VALUE,Long.MIN_VALUE};private JsonObject state,dataLamp,stopHints=new JsonObject();private String error="",godNav="";
    private SkillStopPresentation skill=SkillStopPresentation.EMPTY;
    private NoLcdPresentation noLcd=NoLcdPresentation.EMPTY;
    private final SkillStopPresentation.NoticeGate skillNotices=new SkillStopPresentation.NoticeGate();
    public SlotViewState(LongSupplier nanos){this(nanos,System::currentTimeMillis);}
    SlotViewState(LongSupplier nanos,LongSupplier millis){time=Objects.requireNonNull(nanos);wallTimeMs=Objects.requireNonNull(millis);}
    public void receive(Envelope envelope) {
        JsonObject b=envelope.payload();long now=time.getAsLong();
        if(envelope.packetType()!=PacketType.PUBLIC_STATE)flushPendingPublicState(
                envelope.packetType()==PacketType.SPIN_START||envelope.packetType()==PacketType.OPEN_MACHINE);
        if(envelope.packetType()==PacketType.OPEN_MACHINE){skill=SkillStopPresentation.EMPTY;noLcd=NoLcdPresentation.EMPTY;displayedNoLcd=NoLcdPresentation.EMPTY;skillNotices.clear();}
        switch(envelope.packetType()) {
            case OPEN_MACHINE -> {session=UUID.fromString(b.get("sessionId").getAsString());machine=b.get("machineId").getAsInt();machineType=b.has("machineType")?b.get("machineType").getAsString():"JUGGLER";spin=null;state=null;dataLamp=null;stopHints=new JsonObject();error="";godNav="";spinning=false;notice=false;blink=false;godFreeze=false;noLcdReverseCorrected=false;Arrays.fill(noLcdReverseOffsets,0);displayedNoLcd=NoLcdPresentation.EMPTY;noLcdRevealAt=Long.MIN_VALUE;pendingPublicState=null;noLcdLampBlinkAt=Long.MIN_VALUE;godFreezeAt=Long.MIN_VALUE;godImpactAt=Long.MIN_VALUE;godPresentationAt=Long.MIN_VALUE;godPresentationStartEpochMs=0;Arrays.fill(godPresentationStart,0);Arrays.fill(godRevealed,false);Arrays.fill(godRevealAt,Long.MIN_VALUE);nextGameAt=0;Arrays.fill(stops,null);Arrays.fill(presses,null);Arrays.fill(rest,0);Arrays.fill(noLcdFlash,null);Arrays.fill(noLcdFlashAt,Long.MIN_VALUE);}
            case PUBLIC_STATE -> {if(matches(b)) {
                long remaining="NO_LCD".equals(machineType)&&spin!=null
                        &&!b.get("gameState").getAsString().contains("SPINNING")
                        ?visualStopRemainingNanos():0L;
                if(remaining>0){
                    if(pendingPublicState==null){
                        pendingPublicApplyAt=now+remaining;
                        pendingPublicDeadline=now+2_000_000_000L;
                    }
                    pendingPublicState=b.deepCopy();
                }else applyPublicState(b,now);
            }}
            case SPIN_START -> {if(matches(b)) {
                // Capture the phase tracked before this spin: omen entry is
                // the only NO_LCD reverse spin starting from NORMAL (see
                // NoLcdChanceLamp). A public state must have been seen, so
                // the default NORMAL phase alone never triggers the blink.
                String phaseBeforeSpin=noLcd.phase();boolean phaseKnown=state!=null;
                double[] restBeforeSpin=rest.clone();
                NoLcdPresentation displayedBeforeSpin=displayedNoLcd;
                if("SKILL_STOP".equals(machineType))skill=SkillStopPresentation.read(b);
                if("NO_LCD".equals(machineType))noLcd=NoLcdPresentation.read(b);
                spin=UUID.fromString(b.get("spinId").getAsString());animation=b.get("animation").getAsString();spinAt=now;spinning=true;
                noLcdLampBlinkAt="NO_LCD".equals(machineType)&&phaseKnown
                        &&NoLcdChanceLamp.isOmenEntryReverse(phaseBeforeSpin,"REVERSE_FAST".equals(animation))
                        ?now:Long.MIN_VALUE;
                boolean resumed="RESUME_NORMAL".equals(animation);
                godFreeze=b.has("godFreeze")&&b.get("godFreeze").getAsBoolean();
                godFreezeAt=godFreeze?(resumed?now-165_000_000L:now):Long.MIN_VALUE;godImpactAt=Long.MIN_VALUE;
                Arrays.fill(godRevealed,false);Arrays.fill(godRevealAt,Long.MIN_VALUE);error="";
                stopEnableAfterMs=b.has("stopEnableAfterMs")?b.get("stopEnableAfterMs").getAsInt():ReelMotion.Profile.valueOf(animation).clientDelayMs();
                stopHints=b.has("stopHints")?b.getAsJsonObject("stopHints").deepCopy():new JsonObject();
                godNav=b.has("godNav")?b.get("godNav").getAsString():"";
                var phases=b.getAsJsonObject("startPhase");for(int i=0;i<3;i++)starts[i]=phases.get(new String[]{"left","center","right"}[i]).getAsDouble();Arrays.fill(stops,null);Arrays.fill(presses,null);Arrays.fill(noLcdFlash,null);Arrays.fill(noLcdFlashAt,Long.MIN_VALUE);
                // NO_LCD reverse announcement: the server startPhase is left
                // untouched on the wire, but the local display start is
                // back-computed from the fixed alignment so the 700 ms
                // REVERSE_FAST trajectory ends exactly on it (no jump when
                // the automatic REEL_STOP packets land).
                noLcdReverseCorrected=false;Arrays.fill(noLcdReverseOffsets,0);
                displayedNoLcd=noLcd;noLcdRevealAt=Long.MIN_VALUE;
                if("NO_LCD".equals(machineType)&&"REVERSE_FAST".equals(animation)){
                    int[] targets=NoLcdReverseMotion.targetsForPhase(noLcd.phase());
                    if(targets!=null){
                        for(int i=0;i<3;i++){
                            starts[i]=NoLcdReverseMotion.correctedStart(targets[i]);
                            // Blend from the display the reel was resting
                            // on so the reverse spin does not teleport.
                            noLcdReverseOffsets[i]=NoLcdReverseMotion.startOffset(restBeforeSpin[i],targets[i]);
                        }
                        noLcdReverseCorrected=true;
                        // Keep the pre-spin phase label / remaining /
                        // blue-stock icon until the alignment lands.
                        displayedNoLcd=displayedBeforeSpin;
                        noLcdRevealAt=now+700_000_000L;
                    }
                }
                if(resumed&&state!=null&&state.has("stoppedMask"))for(int i=0;i<3;i++)if((state.get("stoppedMask").getAsInt()&(1<<i))!=0){
                    stops[i]=new Stop(rest[i],rest[i],now,0);
                    if(godFreeze){godRevealed[i]=true;godRevealAt[i]=now-250_000_000L;}
                }
            }}
            case REEL_STOP -> {if(matchesSpin(b)) {
                int reel=switch(b.get("reel").getAsString()){case "LEFT"->0;case "CENTER"->1;case "RIGHT"->2;default->throw new IllegalArgumentException("Unknown reel");};
                Press press=presses[reel];int target=b.get("stopIndex").getAsInt();int pressed=b.has("pressedIndex")?b.get("pressedIndex").getAsInt():-1;
                if(b.has("automatic")&&b.get("automatic").getAsBoolean()){
                    // Server-driven simultaneous stop. Normally the local
                    // trajectory has already landed on the alignment; if
                    // the packet beats the local 700 ms mark (spin packet
                    // delayed in transit), glide the rest of the way over
                    // the remaining time instead of snapping early.
                    presses[reel]=null;rest[reel]=target;
                    long reverseRemaining=noLcdReverseCorrected?spinAt+700_000_000L-now:0L;
                    if(reverseRemaining>0){
                        double from=phase(reel);
                        double diff=wrap(target-from);
                        double endpoint=from+(diff>10.5?diff-21.0:diff);
                        stops[reel]=new Stop(from,endpoint,now,reverseRemaining);
                    }else stops[reel]=new Stop(target,target,now,0);
                } else if(press!=null&&press.stopIndex()<0&&"NO_LCD".equals(machineType)){
                    // NO_LCD reply to a press that already started its
                    // predictive slip-0 stop motion at the button edge.
                    // Splice from the current displayed phase to the
                    // authoritative stop over the remaining server
                    // duration: position-continuous, and the endpoint is
                    // the first occurrence at or behind the pressed index,
                    // so a successful eye-stop never gains an extra lap
                    // however long the reply took.
                    double from=phase(reel);presses[reel]=null;rest[reel]=target;
                    // Nearest occurrence, not first-at-or-behind: the
                    // NO_LCD pressed index is the nearest symbol position
                    // (see localInput), so a press just past the aim
                    // centre has its slip-0 target slightly ahead of the
                    // displayed phase. First-at-or-behind would send that
                    // stop almost a full lap around.
                    double endpoint=nearestEndpoint(from,target);
                    long elapsedMs=Math.max(0L,(now-press.at())/1_000_000L);
                    int remainingMs=(int)Math.max(0L,b.get("durationMs").getAsInt()-elapsedMs);
                    int continuity=(int)Math.ceil(Math.abs(endpoint-from)/ReelMotion.NORMAL_SPEED*1000.0-1e-9);
                    int visualMs=Math.max(remainingMs,continuity);
                    stops[reel]=new Stop(from,endpoint,now,visualMs*1_000_000L);
                } else if(press!=null&&press.pressedIndex()==pressed&&press.stopIndex()==target){
                    presses[reel]=null;rest[reel]=target;
                } else {
                    double from=phase(reel);presses[reel]=null;int requested=b.get("durationMs").getAsInt();
                    double endpoint=stopEndpoint(from,target);int visualMs=visualDurationMs(from,endpoint,requested);
                    stops[reel]=new Stop(from,endpoint,now,visualMs*1_000_000L);rest[reel]=target;
                }
                if("NO_LCD".equals(machineType)&&b.has("noLcdFlash")
                        &&NoLcdFlash.isFlashName(b.get("noLcdFlash").getAsString())){
                    // Blink from the visual landing, not the packet
                    // arrival; a late packet starts it immediately.
                    Stop visual=stops[reel];
                    noLcdFlash[reel]=b.get("noLcdFlash").getAsString();
                    noLcdFlashAt[reel]=visual==null?now:Math.max(now,visual.at()+visual.duration());
                }
                if(godFreeze){
                    godRevealed[reel]=true;
                    Stop visual=stops[reel];
                    godRevealAt[reel]=visual==null?now:visual.at()+visual.duration();
                }
                if(b.has("nextStopHints"))stopHints=b.getAsJsonObject("nextStopHints").deepCopy();
                if(allStopped()){
                    nextGameAt=spinAt+MIN_GAME_INTERVAL_NANOS;
                    if(godFreeze){
                        godImpactAt=now;
                        for(long at:godRevealAt)if(at!=Long.MIN_VALUE)godImpactAt=Math.max(godImpactAt,at);
                    }
                }
            }}
            case NOTICE -> {if(matchesSpin(b)){notice="ON".equals(b.get("lamp").getAsString());blink="FAST_BLINK_1S".equals(b.get("pattern").getAsString());noticeAt=now;}}
            case DATA_LAMP -> {if(b.has("machineId")&&b.get("machineId").getAsInt()==machine)dataLamp=b.deepCopy();}
            case ACTION_REJECTED,ERROR -> {if(b.has("errorCode"))error=b.get("errorCode").getAsString();for(int i=0;i<3;i++)if(presses[i]!=null){
                if(presses[i].stopIndex()<0&&spinning){
                    // Rejected NO_LCD press: resume full-speed spinning
                    // from the phase the predictive stop had reached
                    // instead of jumping back to the untouched trajectory.
                    double current=phase(i);
                    starts[i]=current-machineDistance((now-spinAt)/1e9);
                }
                presses[i]=null;stops[i]=null;
            }}
            default -> {}
        }
    }
    private void applyPublicState(JsonObject b,long now) {

                if("SKILL_STOP".equals(machineType))skill=SkillStopPresentation.read(b);
                if("NO_LCD".equals(machineType)){noLcd=NoLcdPresentation.read(b);if(now>=noLcdRevealAt)displayedNoLcd=noLcd;}
                state=b.deepCopy();if(b.has("machineType"))machineType=b.get("machineType").getAsString();notice=b.get("lampOn").getAsBoolean();error="";
                var display=b.getAsJsonObject("displayStops");
                for(int i=0;i<3;i++){rest[i]=display.get(new String[]{"left","center","right"}[i]).getAsDouble();if(spin==null)starts[i]=rest[i];}
                long presentationEpoch=b.has("godPresentationStartMs")?b.get("godPresentationStartMs").getAsLong():0L;
                if(presentationEpoch>0){
                    if(godPresentationStartEpochMs!=presentationEpoch){
                        godPresentationStartEpochMs=presentationEpoch;
                        for(int i=0;i<3;i++)godPresentationStart[i]=display.get(new String[]{"left","center","right"}[i]).getAsDouble();
                        if(godFreeze){
                            long visualEnd=now;
                            for(long revealAt:godRevealAt)if(revealAt!=Long.MIN_VALUE)visualEnd=Math.max(visualEnd,revealAt);
                            godPresentationAt=visualEnd;
                        }else{
                            long elapsedMs=Math.max(0L,wallTimeMs.getAsLong()-presentationEpoch);
                            godPresentationAt=now-elapsedMs*1_000_000L;
                        }
                    }
                }else{
                    godPresentationStartEpochMs=0L;godPresentationAt=Long.MIN_VALUE;
                }
                boolean authoritativeGod=b.has("godFreeze")&&b.get("godFreeze").getAsBoolean();
                if(authoritativeGod){
                    godFreeze=true;
                    if(godFreezeAt==Long.MIN_VALUE)godFreezeAt=now-165_000_000L;
                    int mask=b.has("stoppedMask")?b.get("stoppedMask").getAsInt():0;
                    boolean completed="BIG_READY".equals(b.get("gameState").getAsString());
                    for(int i=0;i<3;i++)if(completed||(mask&(1<<i))!=0){
                        godRevealed[i]=true;
                        if(godRevealAt[i]==Long.MIN_VALUE)godRevealAt[i]=now-250_000_000L;
                    }
                }
                if(!b.get("gameState").getAsString().contains("SPINNING")){
                    spinning=false;
                    boolean holdGodResult=authoritativeGod&&allGodRevealed();
                    if(!holdGodResult){godFreeze=false;godFreezeAt=Long.MIN_VALUE;Arrays.fill(godRevealed,false);Arrays.fill(godRevealAt,Long.MIN_VALUE);}
                    stopHints=new JsonObject();godNav="";Arrays.fill(presses,null);
                }
            
    }
    private void flushPendingPublicState(boolean force){
        if(pendingPublicState==null)return;
        long now=time.getAsLong();
        if(!force&&now<pendingPublicApplyAt&&now<pendingPublicDeadline)return;
        JsonObject pending=pendingPublicState;pendingPublicState=null;
        applyPublicState(pending,now);
    }
    /** Time until every reel has visually landed (0 when already still). */
    public long visualStopRemainingNanos(){
        long now=time.getAsLong();long remaining=0;
        if(noLcdReverseCorrected)remaining=Math.max(remaining,spinAt+700_000_000L-now);
        for(Stop stop:stops)if(stop!=null)
            remaining=Math.max(remaining,stop.at()+stop.duration()-now);
        return Math.max(0L,remaining);
    }
    /**
     * Begin the exact server-precomputed stop motion at the local button edge. The returned
     * pressed index is sent back to Paper, which validates timing and uses that same index.
     */
    public int localInput(PacketType action){
        flushPendingPublicState(false);
        if(!spinning||(hasPendingPress()&&!"NO_LCD".equals(machineType)))return -1;
        int reel=switch(action){case STOP_LEFT->0;case STOP_CENTER->1;case STOP_RIGHT->2;case SPACE_ACTION->nextPendingReel();default->-1;};
        if(reel<0||stops[reel]!=null)return -1;
        if("NO_LCD".equals(machineType)&&"REVERSE_FAST".equals(animation))return -1;
        double from=phase(reel);
        // NO_LCD eye-stop reading is keyed to the aim symbol sitting in
        // the top row (left BAR / center RED7 / right BLUE7), which is
        // the integer phase (left 5 / center 12 / right 19) with the
        // symbol centred in the top slot. Floor would accept only the
        // half-symbol before that centre (phase 12.0-13.0, symbol still
        // entering from above) and reject the half after it (11.5-12.0,
        // symbol leaving the top slot), so a press timed on the visible
        // top symbol systematically missed the reading. Nearest index
        // centres the one-symbol window on the visible aim position.
        // Other machines keep floor: their stop hints are keyed by it.
        boolean noLcd="NO_LCD".equals(machineType);
        int pressed=noLcd?Math.floorMod((int)Math.round(from),21):(int)Math.floor(from);
        JsonObject hint=noLcd?null:hint(reel,pressed);
        if(hint==null){
            // NO_LCD stop hints are not sent to the client (they would leak
            // the drawn role), so the authoritative slip is unknown at the
            // button edge. Start the slip-0 stop motion immediately --
            // decelerate onto the pressed index over durationMs(0) -- and
            // record the press phase/time. That motion is identical for
            // every role, so it leaks nothing; when the REEL_STOP reply
            // arrives, the reel splices from wherever the predictive
            // motion has reached to the authoritative stop (see REEL_STOP),
            // which is at most the slip distance further. A successful
            // eye-stop therefore lands on time even if the reply is late,
            // and other reels stay stoppable while a reply is pending.
            // Other machines keep requiring a hint.
            if(!"NO_LCD".equals(machineType))return -1;
            long now=time.getAsLong();
            presses[reel]=new Press(pressed,-1,now,from);
            stops[reel]=new Stop(from,nearestEndpoint(from,pressed),now,ReelMotion.durationMs(0)*1_000_000L);
            rest[reel]=pressed;
            return pressed;
        }
        int target=hint.get("stopIndex").getAsInt(),requested=hint.get("durationMs").getAsInt();long now=time.getAsLong();
        double endpoint=stopEndpoint(from,target);int visualMs=visualDurationMs(from,endpoint,requested);
        stops[reel]=new Stop(from,endpoint,now,visualMs*1_000_000L);presses[reel]=new Press(pressed,target,now,from);rest[reel]=target;return pressed;
    }
    private JsonObject hint(int reel,int pressed){
        String name=new String[]{"left","center","right"}[reel];if(!stopHints.has(name))return null;JsonArray a=stopHints.getAsJsonArray(name);return pressed>=0&&pressed<a.size()?a.get(pressed).getAsJsonObject():null;
    }
    private boolean hasPendingPress(){for(var p:presses)if(p!=null)return true;return false;}
    private boolean allStopped(){for(var s:stops)if(s==null)return false;return true;}
    private boolean allGodRevealed(){for(int i=0;i<3;i++)if(!godRevealed(i))return false;return true;}
    private int nextPendingReel(){
        // NO_LCD receives no stop hints; any reel that has not stopped yet
        // is pending (reverse announcements take no stop input at all).
        if("NO_LCD".equals(machineType)){
            if("REVERSE_FAST".equals(animation))return -1;
            for(int i=0;i<3;i++)if(stops[i]==null&&presses[i]==null)return i;return -1;
        }
        for(int i=0;i<3;i++)if(stops[i]==null&&stopHints.has(new String[]{"left","center","right"}[i]))return i;return -1;
    }
    private boolean leverReadyState(){
        if(state==null||!state.has("gameState"))return false;
        return switch(state.get("gameState").getAsString()){
            case "NORMAL_BETTED","REPLAY_READY","BONUS_ENTRY_BETTED_BIG","BONUS_ENTRY_BETTED_REG","BIG_BETTED","REG_BETTED"->true;
            default->false;
        };
    }
    public boolean shouldQueueLever(){return !spinning&&leverReadyState()&&time.getAsLong()<nextGameAt;}
    public boolean queuedLeverReady(){return !spinning&&leverReadyState()&&time.getAsLong()>=nextGameAt;}
    public long nextGameRemainingNanos(){return Math.max(0,nextGameAt-time.getAsLong());}
    public boolean matches(JsonObject b){return session!=null&&b.has("sessionId")&&b.has("machineId")&&session.toString().equals(b.get("sessionId").getAsString())&&machine==b.get("machineId").getAsInt();}
    public boolean matchesSpin(JsonObject b){return spin!=null&&b.has("spinId")&&spin.toString().equals(b.get("spinId").getAsString());}
    public int skillRemaining(){return skill.remaining();}
    private NoLcdPresentation shownNoLcd(){
        flushPendingPublicState(false);
        return noLcdRevealAt!=Long.MIN_VALUE&&time.getAsLong()<noLcdRevealAt?displayedNoLcd:noLcd;
    }
    public String noLcdPhase(){return shownNoLcd().phase();}
    public int noLcdRemaining(){return shownNoLcd().remaining();}
    public boolean noLcdBlueStockLamp(){return shownNoLcd().blueStockLamp();}
    /** Eye-stop flash background colour for a reel, or 0 when not blinking. */
    public int noLcdFlashColor(int reel){
        if(reel<0||reel>2||noLcdFlashAt[reel]==Long.MIN_VALUE)return 0;
        return NoLcdFlash.colorAt(noLcdFlash[reel],time.getAsLong()-noLcdFlashAt[reel]);
    }
    /** Reel background with the omen tint; the eye-stop flash wins. */
    public int noLcdReelBackground(int reel,int base){
        return NoLcdOmenTint.reelBackground(noLcdPhase(),base,noLcdFlashColor(reel));
    }
    public String skillChallengeTexture(){return "SKILL_STOP".equals(machineType)?skill.target().texture():null;}
    public String skillChallenge(){return skill.target().name();}
    public boolean acceptSkillSuccess(JsonObject body){return "SKILL_STOP".equals(machineType)&&matchesSpin(body)&&skillNotices.accept(body.get("spinId").getAsString());}
    public static double wrap(double value){return ReelMotion.wrap(value);}
    public static double distance(String animation,double seconds){return ReelMotion.delta(ReelMotion.Profile.valueOf(animation),seconds);}
    private double machineWrap(double value){return "GOD".equals(machineType)?GodReelStrip.wrap(value):ReelMotion.wrap(value);}
    private double machineDistance(double seconds){
        double delta=ReelMotion.delta(ReelMotion.Profile.valueOf(animation),seconds);
        return "GOD".equals(machineType)?delta*(GodReelStrip.STOPS/21.0):delta;
    }
    /** Unwrapped occurrence of target nearest to from (within half a lap). */
    private static double nearestEndpoint(double from,int target){
        double diff=ReelMotion.wrap(target-from);
        return from+(diff>10.5?diff-21.0:diff);
    }
    private double stopEndpoint(double from,int target){
        return "GOD".equals(machineType)?GodReelStrip.normalStopEndpoint(from,target):ReelMotion.normalStopEndpoint(from,target);
    }
    private int visualDurationMs(double from,double endpoint,int requested){
        if(!"GOD".equals(machineType))return ReelMotion.visualDurationMs(from,endpoint,requested);
        double exactMs=(from-endpoint)/(ReelMotion.NORMAL_SPEED*GodReelStrip.STOPS/21.0)*1000.0;
        return Math.max(requested,(int)Math.ceil(exactMs-1e-9));
    }
    public double phase(int reel){
        flushPendingPublicState(false);
        long now=time.getAsLong();
        if(!spinning&&godPresentationAt!=Long.MIN_VALUE)return godPresentationPhase(reel,now);
        Stop stop=stops[reel];
        if(stop!=null){double p=stop.duration==0?1:Math.min(1,Math.max(0,(now-stop.at)/(double)stop.duration));return p>=1?rest[reel]:machineWrap(stop.from+(stop.target-stop.from)*p);}
        if(!spinning)return machineWrap(rest[reel]);
        double seconds=(now-spinAt)/1e9;
        // Corrected NO_LCD reverse trajectory, blended from the previous
        // rest display; holds the alignment from 700 ms on so a late
        // automatic REEL_STOP cannot snap back.
        if(noLcdReverseCorrected){
            int[] targets=NoLcdReverseMotion.targetsForPhase(noLcd.phase());
            if(targets!=null)return NoLcdReverseMotion.phaseAt(targets[reel],seconds,noLcdReverseOffsets[reel]);
            seconds=Math.min(seconds,NoLcdReverseMotion.STOP_SECONDS);
        }
        return machineWrap(starts[reel]+machineDistance(seconds));
    }
    private double godPresentationPhase(int reel,long now){
        long elapsed=Math.max(0L,now-godPresentationAt);
        double start=godPresentationStart[reel];
        if(elapsed<=GOD_PRESENTATION_START_DELAY_NANOS)return machineWrap(start);
        if(elapsed>=GOD_PRESENTATION_SPIN_NANOS)return GOD_PRESENTATION_TARGET;
        double target=GOD_PRESENTATION_TARGET;
        while(target<=start)target+=21.0;
        target+=42.0;
        double t=(elapsed-GOD_PRESENTATION_START_DELAY_NANOS)/(double)(GOD_PRESENTATION_SPIN_NANOS-GOD_PRESENTATION_START_DELAY_NANOS);
        double eased=Math.sin(t*Math.PI/2.0);
        return machineWrap(start+(target-start)*eased);
    }
    public boolean lampOn(){flushPendingPublicState(false);
        if("NO_LCD".equals(machineType)){
            // Blink only during the omen-entry reverse spin; afterwards
            // follow the server lamp state steadily (held bonus = on,
            // otherwise off), ignoring any notice blink pattern.
            if(noLcdLampBlinkAt!=Long.MIN_VALUE){
                long elapsed=time.getAsLong()-noLcdLampBlinkAt;
                if(NoLcdChanceLamp.blinkActive(elapsed))return NoLcdChanceLamp.blinkVisible(elapsed);
            }
            return notice;
        }
        long elapsed=time.getAsLong()-noticeAt;return notice&&(!blink||elapsed>=1_000_000_000L||elapsed/100_000_000L%2==0);
    }
    public boolean canSend(PacketType action){
        if(godPresentationLocked()&&Set.of(PacketType.SPACE_ACTION,PacketType.STOP_LEFT,PacketType.STOP_CENTER,PacketType.STOP_RIGHT).contains(action))return false;
        if(!spinning||!Set.of(PacketType.SPACE_ACTION,PacketType.STOP_LEFT,PacketType.STOP_CENTER,PacketType.STOP_RIGHT).contains(action))return true;
        long elapsed=time.getAsLong()-spinAt;
        long lock=Math.max(stopEnableAfterMs*1_000_000L,godFreeze?GOD_FREEZE_INPUT_LOCK_NANOS:0L);
        if(elapsed<lock||(hasPendingPress()&&!"NO_LCD".equals(machineType)))return false;
        int reel=switch(action){case STOP_LEFT->0;case STOP_CENTER->1;case STOP_RIGHT->2;case SPACE_ACTION->nextPendingReel();default->-1;};
        if(reel<0||stops[reel]!=null||presses[reel]!=null)return false;
        // NO_LCD has no client stop hints to gate on; reverse
        // announcements are server-driven and accept no stop input.
        if("NO_LCD".equals(machineType))return !"REVERSE_FAST".equals(animation);
        return stopHints.has(new String[]{"left","center","right"}[reel]);
    }
    public JsonObject publicState(){flushPendingPublicState(false);return state==null?null:state.deepCopy();}
    public JsonObject dataLamp(){return dataLamp==null?null:dataLamp.deepCopy();}
    /** Render-thread read-only view. Avoid cloning the 100-row history + graph every frame. */
    JsonObject dataLampView(){return dataLamp;}
    public String error(){return error;}
    public int machineId(){return machine;}
    public String machineType(){return machineType;}
    public String godNav(){return godNav;}
    public boolean godFreeze(){return godFreeze;}
    public boolean godPresentationActive(){return godPresentationAt!=Long.MIN_VALUE;}
    public boolean godPresentationLocked(){return godPresentationAt!=Long.MIN_VALUE&&time.getAsLong()-godPresentationAt<GOD_PRESENTATION_LOCK_NANOS;}
    public long godPresentationElapsedMillis(){return godPresentationAt==Long.MIN_VALUE?-1L:Math.max(0L,(time.getAsLong()-godPresentationAt)/1_000_000L);}
    public long godPresentationStartRemainingNanos(){return godPresentationAt==Long.MIN_VALUE?0L:Math.max(0L,godPresentationAt-time.getAsLong());}
    public long godFreezeElapsedMillis(){return !godFreeze||godFreezeAt==Long.MIN_VALUE?-1L:Math.max(0L,(time.getAsLong()-godFreezeAt)/1_000_000L);}
    public boolean godFreezeInputLocked(){return godFreeze&&time.getAsLong()-spinAt<GOD_FREEZE_INPUT_LOCK_NANOS;}
    public boolean godRevealed(int reel){return reel>=0&&reel<3&&godRevealed[reel]&&godRevealAt[reel]!=Long.MIN_VALUE&&time.getAsLong()>=godRevealAt[reel];}
    public int godStoppedCount(){int count=0;for(var stop:stops)if(stop!=null)count++;return count;}
    public boolean godFirstBigAudio(){return state!=null&&state.has("godFirstBigAudio")&&state.get("godFirstBigAudio").getAsBoolean();}
    public long godRevealAgeMillis(int reel){return !godRevealed(reel)?-1L:Math.max(0L,(time.getAsLong()-godRevealAt[reel])/1_000_000L);}
    public boolean godImpactActive(){return godImpactAt!=Long.MIN_VALUE&&time.getAsLong()-godImpactAt<GOD_IMPACT_NANOS;}
    public long godImpactAgeMillis(){return godImpactAt==Long.MIN_VALUE?-1L:Math.max(0L,(time.getAsLong()-godImpactAt)/1_000_000L);}
    public boolean stockLampOn(){return state!=null&&state.has("stockLampOn")&&state.get("stockLampOn").getAsBoolean();}
    public String settingHintColor(){return state!=null&&state.has("settingHintColor")?state.get("settingHintColor").getAsString():"OFF";}
    public String value(String name){flushPendingPublicState(false);return state!=null&&state.has(name)?state.get(name).getAsString():"—";}
}
