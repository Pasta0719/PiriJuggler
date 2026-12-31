package jp.pirijuggler.fabric.ui;

import net.minecraft.client.MinecraftClient;
import net.minecraft.client.sound.AbstractSoundInstance;
import net.minecraft.client.sound.PositionedSoundInstance;
import net.minecraft.client.sound.SoundInstance;
import net.minecraft.client.sound.MovingSoundInstance;
import net.minecraft.registry.*;
import net.minecraft.sound.SoundCategory;
import net.minecraft.sound.SoundEvent;
import net.minecraft.util.Identifier;
import java.util.*;
import java.util.function.Predicate;

/** Accepts user-supplied OGG resources. No synthesis, encoding or replacement audio. */
public final class PiriSounds {
    private static final List<String> BASE=List.of("notice","notice_strong","tenpai","bet","lever","stop","payout","error","bonus_start","bonus_end","big_bgm","reg_bgm");
    public static final List<String> NAMES;
    static {
        var names=new ArrayList<String>(BASE);
        for(String base:BASE)names.add("juggler_god_"+base);
        names.add("god_freeze");
        names.addAll(List.of(
                "juggler_god_god_freeze",
                "juggler_god_god_stop_1",
                "juggler_god_god_stop_2",
                "juggler_god_god_stop_3",
                "juggler_god_god_bonus_start",
                "juggler_god_god_bonus_end",
                "juggler_god_god_big_bgm",
                "hyper_dog_cz_success"
        ));
        NAMES=List.copyOf(names);
    }
    private static final Map<String,SoundEvent> EVENTS=new HashMap<>();
    private static final PriorityQueue<Pending> QUEUE=new PriorityQueue<>(Comparator.comparingLong(Pending::at));
    private static SoundInstance loop;private static String loopName;private static final List<SoundInstance> ONE_SHOTS=new ArrayList<>();private static final Map<Integer,PositionalLoopSound> REMOTE_LOOPS=new HashMap<>();private static final Map<Integer,List<SoundInstance>> REMOTE_ONE_SHOTS=new HashMap<>();
    private record Pending(String name,long at,long fadeStartAt,long fadeDurationNanos){}
    /**
     * One-shot whose volume ramps down after it starts. It must be a
     * TickableSoundInstance (via MovingSoundInstance): SoundSystem only
     * re-applies volume/pitch/position to the channel for ticking sounds,
     * so rewriting the volume field of a plain AbstractSoundInstance
     * after play() never reaches the speakers and the fade silently does
     * nothing until the sound is stopped abruptly.
     */
    static final class DuckableOneShot extends MovingSoundInstance {
        private final float baseVolume;
        private final long fadeStartAt,fadeDurationNanos;
        DuckableOneShot(SoundEvent event,long fadeStartAt,long fadeDurationNanos){
            this(event,1.0f,true,0,0,0,fadeStartAt,fadeDurationNanos);
        }
        DuckableOneShot(SoundEvent event,float baseVolume,boolean relative,double x,double y,double z,
                        long fadeStartAt,long fadeDurationNanos){
            super(event,SoundCategory.MASTER,SoundInstance.createRandom());
            repeat=false;repeatDelay=0;this.relative=relative;
            attenuationType=SoundInstance.AttenuationType.NONE;
            this.baseVolume=Math.max(0f,baseVolume);volume=this.baseVolume;pitch=1.0f;
            this.x=x;this.y=y;this.z=z;
            this.fadeStartAt=fadeStartAt;this.fadeDurationNanos=fadeDurationNanos;
        }
        @Override public void tick(){tickAt(System.nanoTime());}
        void tickAt(long now){
            long elapsed=now-fadeStartAt;
            volume=baseVolume*fadeVolume(elapsed,fadeDurationNanos);
            if(elapsed>=fadeDurationNanos)setDone();
        }
    }
    /** Fade curve: full volume before the fade, silence at/after its end. */
    static float fadeVolume(long elapsedNanos,long durationNanos){
        if(durationNanos<=0)return elapsedNanos>=0?0f:1f;
        if(elapsedNanos<=0)return 1f;
        if(elapsedNanos>=durationNanos)return 0f;
        double t=elapsedNanos/(double)durationNanos;
        return (float)((1.0-t)*(1.0-t));
    }
    private static final class PositionalLoopSound extends MovingSoundInstance {
        private PositionalLoopSound(SoundEvent event,double x,double y,double z,float volume){super(event,SoundCategory.MASTER,SoundInstance.createRandom());repeat=true;repeatDelay=0;relative=false;attenuationType=SoundInstance.AttenuationType.NONE;this.volume=volume;pitch=1.0f;this.x=x;this.y=y;this.z=z;}
        private void volume(float value){this.volume=Math.max(0f,value);}
        @Override public void tick(){}
    }
    private static final class PositionalOneShotSound extends AbstractSoundInstance {
        private PositionalOneShotSound(SoundEvent event,double x,double y,double z,float volume){super(event,SoundCategory.MASTER,SoundInstance.createRandom());repeat=false;repeatDelay=0;relative=false;attenuationType=SoundInstance.AttenuationType.NONE;this.volume=volume;pitch=1.0f;this.x=x;this.y=y;this.z=z;}
    }
    private static final class LoopSound extends AbstractSoundInstance {
        private LoopSound(SoundEvent event){super(event,SoundCategory.MASTER,SoundInstance.createRandom());repeat=true;repeatDelay=0;relative=true;attenuationType=SoundInstance.AttenuationType.NONE;volume=0.45f;pitch=1.0f;}
    }
    public static void register(){for(String name:NAMES){var id=Identifier.of("piri",name);EVENTS.put(name,Registry.register(Registries.SOUND_EVENT,id,SoundEvent.of(id)));}}
    public static void queue(String name,int count,long spacingNanos){queueAfter(name,count,spacingNanos,0);}
    public static void queueAfter(String name,int count,long spacingNanos,long delayNanos){if(!EVENTS.containsKey(name))throw new IllegalArgumentException(name);long now=System.nanoTime()+Math.max(0L,delayNanos);for(int i=0;i<count;i++)QUEUE.add(new Pending(name,now+spacingNanos*i,0,0));}
    /**
     * Queue one play whose volume fades to silence starting
     * fadeStartDelayNanos after the queue call, over fadeDurationNanos,
     * and is then stopped. Used so a long announcement jingle does not
     * bury the notice that follows it; other callers are unaffected.
     */
    public static void queueWithFadeOut(String name,long fadeStartDelayNanos,long fadeDurationNanos){
        if(!EVENTS.containsKey(name))throw new IllegalArgumentException(name);
        long now=System.nanoTime();
        QUEUE.add(new Pending(name,now,now+Math.max(0L,fadeStartDelayNanos),Math.max(0L,fadeDurationNanos)));
    }
    public static void tick(){
        long now=System.nanoTime();
        while(!QUEUE.isEmpty()&&QUEUE.peek().at<=now){Pending pending=QUEUE.remove();play(pending);}
        // Fades advance inside DuckableOneShot.tick(), driven by
        // SoundSystem, which is what pushes the new volume to the channel.
    }
    public static boolean available(String name){return NAMES.contains(name)&&MinecraftClient.getInstance().getResourceManager().getResource(Identifier.of("piri","sounds/"+name+".ogg")).isPresent();}

    /**
     * The production CI build has no user-provided basic OGGs. Without an
     * explicit fallback, every machine loses BET, lever, stop, announcement and
     * payout sound because play() silently returns when the OGG is missing.
     *
     * An actual user OGG ALWAYS has priority; only missing sound files use
     * Minecraft's own registered sound events. The fallback is deliberately
     * available to all machine types, not just HYPER_DOG.
     */
    static Identifier fallbackSoundId(String name){
        if(name==null)return null;
        String base=name.startsWith("juggler_god_")
                ?name.substring("juggler_god_".length()):name;
        String builtin=switch(base){
            case "bet" -> "block.note_block.hat";
            case "lever" -> "block.lever.click";
            case "stop","god_stop_1","god_stop_2","god_stop_3" -> "block.note_block.hat";
            case "tenpai" -> "block.note_block.pling";
            case "payout" -> "entity.experience_orb.pickup";
            case "notice" -> "block.note_block.chime";
            case "notice_strong","hyper_dog_cz_success" -> "entity.player.levelup";
            case "error" -> "block.note_block.bass";
            case "bonus_start","god_bonus_start" -> "entity.player.levelup";
            case "bonus_end","god_bonus_end" -> "block.note_block.bass";
            case "god_freeze" -> "entity.ender_dragon.growl";
            case "big_bgm","god_big_bgm" -> "music_disc.cat";
            case "reg_bgm" -> "music_disc.chirp";
            default -> null;
        };
        return builtin==null?null:Identifier.of("minecraft",builtin);
    }

    private static SoundEvent playableEvent(String name){
        if(!EVENTS.containsKey(name))return null;
        if(available(name))return EVENTS.get(name);
        Identifier builtin=fallbackSoundId(name);
        // Never register or replace a vanilla event. Retrieve the built-in
        // asset from Minecraft's own sound registry instead.
        return builtin!=null&&Registries.SOUND_EVENT.containsId(builtin)
                ?Registries.SOUND_EVENT.get(builtin):null;
    }
    public static String forMachine(String machineType,String base){return resolveForMachine(machineType,base,PiriSounds::available);}
    static String resolveForMachine(String machineType,String base,Predicate<String> available){
        if("JUGGLER_GOD".equals(machineType)||"JUGGLER_GOD_EXTREME".equals(machineType)){
            String dedicated="juggler_god_"+base;
            if(available.test(dedicated))return dedicated;
        }
        return base;
    }
    public static void play(String name){play(new Pending(name,0,0,0));}
    private static void play(Pending pending){
        SoundEvent event=playableEvent(pending.name());
        if(event==null)return;
        if(pending.fadeDurationNanos()>0){
            DuckableOneShot sound=new DuckableOneShot(event,pending.fadeStartAt(),pending.fadeDurationNanos());
            ONE_SHOTS.add(sound);
            MinecraftClient.getInstance().getSoundManager().play(sound);
            return;
        }
        SoundInstance sound=PositionedSoundInstance.master(event,1);
        ONE_SHOTS.add(sound);
        MinecraftClient.getInstance().getSoundManager().play(sound);
    }
    public static void playAt(String name,double x,double y,double z){playAt(name,x,y,z,0.35f);}
    public static void playAt(String name,double x,double y,double z,float volume){
        SoundEvent event=playableEvent(name);
        if(event==null)return;
        SoundInstance sound=new PositionedSoundInstance(event,SoundCategory.MASTER,volume,1,SoundInstance.createRandom(),x,y,z);
        ONE_SHOTS.add(sound);MinecraftClient.getInstance().getSoundManager().play(sound);
    }
    public static void playRemoteAt(int machineId,String name,double x,double y,double z,float volume){
        if(!remotePublicSoundAllowed(name)||volume<=0f)return;
        SoundEvent event=playableEvent(name);
        if(event==null)return;
        SoundInstance sound=new PositionalOneShotSound(event,x,y,z,volume);
        REMOTE_ONE_SHOTS.computeIfAbsent(machineId,ignored->new ArrayList<>()).add(sound);
        MinecraftClient.getInstance().getSoundManager().play(sound);
    }
    /**
     * Positional remote one-shot with the same fade-out the seated player
     * hears, so spectators do not get the announcement jingle cut off
     * abruptly (or left ringing over the notice) at the stop.
     */
    public static void playRemoteAtWithFadeOut(int machineId,String name,double x,double y,double z,float volume,
                                               long fadeStartDelayNanos,long fadeDurationNanos){
        if(!remotePublicSoundAllowed(name)||volume<=0f)return;
        SoundEvent event=playableEvent(name);
        if(event==null)return;
        long now=System.nanoTime();
        SoundInstance sound=new DuckableOneShot(event,volume,false,x,y,z,
                now+Math.max(0L,fadeStartDelayNanos),Math.max(0L,fadeDurationNanos));
        REMOTE_ONE_SHOTS.computeIfAbsent(machineId,ignored->new ArrayList<>()).add(sound);
        MinecraftClient.getInstance().getSoundManager().play(sound);
    }
    public static void startLoop(String name){
        if(!name.equals("big_bgm")&&!name.equals("reg_bgm")&&!name.equals("juggler_god_big_bgm")&&!name.equals("juggler_god_reg_bgm")&&!name.equals("juggler_god_god_big_bgm"))throw new IllegalArgumentException(name);if(name.equals(loopName)&&loop!=null)return;stopLoop();
        SoundEvent event=playableEvent(name);
        if(event==null)return;
        loopName=name;loop=new LoopSound(event);MinecraftClient.getInstance().getSoundManager().play(loop);
    }
    public static void stopLoop(){if(loop!=null)MinecraftClient.getInstance().getSoundManager().stop(loop);loop=null;loopName=null;}
    public static void startRemoteLoop(int machineId,String name,double x,double y,double z){startRemoteLoop(machineId,name,x,y,z,0.18f);}
    public static void startRemoteLoop(int machineId,String name,double x,double y,double z,float volume){
        stopRemoteLoop(machineId);
        SoundEvent event=playableEvent(name);
        if(event==null)return;
        PositionalLoopSound sound=new PositionalLoopSound(event,x,y,z,volume);REMOTE_LOOPS.put(machineId,sound);MinecraftClient.getInstance().getSoundManager().play(sound);
    }
    public static void updateRemoteLoopVolume(int machineId,float volume){PositionalLoopSound sound=REMOTE_LOOPS.get(machineId);if(sound!=null)sound.volume(volume);}
    public static void stopRemoteLoop(int machineId){SoundInstance sound=REMOTE_LOOPS.remove(machineId);if(sound!=null)MinecraftClient.getInstance().getSoundManager().stop(sound);}
    public static void pruneRemoteOneShots(){
        var manager=MinecraftClient.getInstance().getSoundManager();
        REMOTE_ONE_SHOTS.entrySet().removeIf(entry->{
            entry.getValue().removeIf(sound->!manager.isPlaying(sound));
            return entry.getValue().isEmpty();
        });
    }
    static boolean remotePublicSoundAllowed(String name){
        if(name==null)return true;
        String normalized=name.toLowerCase(Locale.ROOT);
        return !"error".equals(normalized)&&!"juggler_god_error".equals(normalized);
    }

    public static void stopRemoteOneShots(int machineId){
        var manager=MinecraftClient.getInstance().getSoundManager();var sounds=REMOTE_ONE_SHOTS.remove(machineId);
        if(sounds!=null)for(SoundInstance sound:sounds)manager.stop(sound);
    }
    public static void stopRemoteAudio(int machineId){stopRemoteOneShots(machineId);stopRemoteLoop(machineId);}
    public static void stopRemoteLoops(){var manager=MinecraftClient.getInstance().getSoundManager();for(SoundInstance sound:REMOTE_LOOPS.values())manager.stop(sound);REMOTE_LOOPS.clear();}
    public static void stopRemoteAudioAll(){
        var manager=MinecraftClient.getInstance().getSoundManager();
        for(var sounds:REMOTE_ONE_SHOTS.values())for(SoundInstance sound:sounds)manager.stop(sound);
        REMOTE_ONE_SHOTS.clear();stopRemoteLoops();
    }
    public static int remoteLoopCount(){return REMOTE_LOOPS.size();}
    public static void stopAll(){
        var manager=MinecraftClient.getInstance().getSoundManager();
        for(SoundInstance sound:ONE_SHOTS)manager.stop(sound);
        ONE_SHOTS.clear();QUEUE.clear();stopLoop();
    }
    public static void reset(){stopAll();}
    private PiriSounds(){}
}
