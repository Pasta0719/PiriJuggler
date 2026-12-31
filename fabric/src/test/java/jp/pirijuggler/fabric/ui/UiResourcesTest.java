package jp.pirijuggler.fabric.ui;
import com.google.gson.*;
import java.nio.file.*;
import java.util.*;
import org.junit.jupiter.api.Test;
import static org.junit.jupiter.api.Assertions.*;
class UiResourcesTest {
    private static final Path ROOT=Path.of(System.getProperty("piri.specRoot"));
    @Test void canvasPreservesAspectAndUsesExactHitboxes(){
        var wide=SlotLayout.Viewport.fit(2560,1080);assertEquals(1,wide.scale());assertEquals(320,wide.x());assertEquals(0,wide.y());assertEquals(720,wide.logicalX(1040));
        var small=SlotLayout.Viewport.fit(960,540);assertEquals(.5,small.scale());assertEquals(0,small.x());assertEquals(0,small.y());
        assertEquals(new SlotLayout.Rect(335,150,135,195),small.clip(new SlotLayout.Rect(670,300,270,390)));
        assertEquals(new SlotLayout.Rect(670,300,900,390),SlotLayout.REELS);assertEquals(new SlotLayout.Rect(350,390,300,170),SlotLayout.LAMP);
        for(var c:SlotLayout.CONTROLS){assertTrue(c.rect().contains(c.rect().x(),c.rect().y()));assertFalse(c.rect().contains(c.rect().x()+c.rect().w(),c.rect().y()));}
    }
    @Test void scissorClipIsGuiCoordinatesTransformedExactlyOnce(){
        // DrawContext.enableScissor (MC 1.21) takes GUI-scaled screen
        // coordinates and does not re-apply the current matrix; the
        // viewport transform maps logical reel rects to those same GUI
        // coordinates. The clip must therefore be the viewport-mapped
        // rect at every window size, including letterboxed ones, for
        // SlotScreen and HyperDogCabinetScreen alike.
        for(double[] size:new double[][]{{1920,1080},{960,540},{2560,1080},{1920,800},{800,600}}){
            var vp=SlotLayout.Viewport.fit(size[0],size[1]);
            for(int reel=0;reel<3;reel++){
                var logical=new SlotLayout.Rect(670+315*reel,300,270,390);
                var clip=vp.clip(logical);
                assertEquals((int)Math.floor(vp.x()+logical.x()*vp.scale()),clip.x());
                assertEquals((int)Math.floor(vp.y()+logical.y()*vp.scale()),clip.y());
                assertTrue(Math.abs(clip.w()-270*vp.scale())<=1.5,"clip width "+clip+" scale "+vp.scale());
                assertTrue(Math.abs(clip.h()-390*vp.scale())<=1.5,"clip height "+clip+" scale "+vp.scale());
                // The drawn reel centre (logical centre through the same
                // viewport transform) lies inside the clip.
                double cx=vp.x()+(logical.x()+135)*vp.scale(),cy=vp.y()+(logical.y()+195)*vp.scale();
                assertTrue(cx>=clip.x()&&cx<clip.x()+clip.w()&&cy>=clip.y()&&cy<clip.y()+clip.h());
            }
        }
    }
    @Test void scissorClipMatchesFramebufferReelRectAtEveryGuiScale(){
        // Same 1920x1080 framebuffer at GUI scales 1..4: the scaled
        // window shrinks, enableScissor multiplies the clip back by the
        // scale factor, and the result must be the reel rect in
        // framebuffer pixels every time. A double transform (logical
        // coordinates, or viewport transform applied twice) breaks this
        // at every scale except one.
        for(int guiScale:new int[]{1,2,3,4}){
            var vp=SlotLayout.Viewport.fit(1920.0/guiScale,1080.0/guiScale);
            for(int reel=0;reel<3;reel++){
                var clip=vp.clip(new SlotLayout.Rect(670+315*reel,300,270,390));
                assertEquals(670+315*reel,clip.x()*guiScale,guiScale,
                        "guiScale="+guiScale+" reel="+reel+" left");
                assertEquals(300,clip.y()*guiScale,guiScale,"guiScale="+guiScale+" top");
                assertEquals(270,clip.w()*guiScale,guiScale+1,"guiScale="+guiScale+" width");
                assertEquals(390,clip.h()*guiScale,guiScale+1,"guiScale="+guiScale+" height");
            }
        }
    }
    @Test void clientReelsAndColorsMatchSpecAndAllSoundIdsAcceptOptionalFiles() throws Exception {
        var lock=JsonParser.parseString(Files.readString(ROOT.resolve("docs/spec-lock.json"))).getAsJsonObject();
        var themeOverrides=Map.of(
            "CABINET_BG","#3C0A10",
            "CABINET_BG_DARK","#220508",
            "BUTTON_RED","#C92734",
            "BUTTON_RED_HOVER","#E64350",
            "BUTTON_RED_PRESSED","#8A1720",
            "PIRI_OFF_BG","#180407",
            "PIRI_OFF_CHILI","#5B1118",
            "PIRI_ON_BG","#2A060A",
            "PIRI_ON_CHILI","#FF3044"
        );
        for(var entry:lock.getAsJsonObject("uiColors").entrySet()){
            String expected=themeOverrides.getOrDefault(entry.getKey(),entry.getValue().getAsString());
            assertEquals(0xff000000|Integer.parseInt(expected.substring(1),16),UiConstants.color(entry.getKey()));
        }
        for(int reel=0;reel<3;reel++)for(int i=0;i<21;i++)assertEquals(lock.getAsJsonObject("reelArrays").getAsJsonArray(new String[]{"LEFT_REEL","CENTER_REEL","RIGHT_REEL"}[reel]).get(i).getAsString().toLowerCase(Locale.ROOT),UiConstants.symbol(reel,i));
        var registry=JsonParser.parseString(Files.readString(ROOT.resolve("fabric/src/main/resources/assets/piri/sounds.json"))).getAsJsonObject();
        var base=List.of("notice","notice_strong","tenpai","bet","lever","stop","payout","error","bonus_start","bonus_end","big_bgm","reg_bgm");
        var ids=new LinkedHashSet<String>(base);
        for(String id:base)ids.add("juggler_god_"+id);
        ids.add("god_freeze");
        ids.addAll(List.of(
                "juggler_god_god_freeze",
                "juggler_god_god_stop_1",
                "juggler_god_god_stop_2",
                "juggler_god_god_stop_3",
                "juggler_god_god_bonus_start",
                "juggler_god_god_bonus_end",
                "juggler_god_god_big_bgm",
                "hyper_dog_cz_success"
        ));
        assertEquals(ids,registry.keySet());
        for(String id:ids){
            JsonElement sound=registry.getAsJsonObject(id).getAsJsonArray("sounds").get(0);
            if(id.endsWith("big_bgm")||id.endsWith("reg_bgm")){
                assertTrue(sound.isJsonObject());
                assertEquals("piri:"+id,sound.getAsJsonObject().get("name").getAsString());
                assertTrue(sound.getAsJsonObject().get("stream").getAsBoolean());
            }else assertEquals("piri:"+id,sound.getAsString());
        }
        // Sound files are deliberately optional: verify the registry contract, never a waveform/hash.
    }
    @Test void jugglerGodPresentationRoutesThroughDedicatedReplaceableNamespace() throws Exception {
        String resolver=Files.readString(ROOT.resolve("fabric/src/main/java/jp/pirijuggler/fabric/ui/JugglerGodAssets.java"));
        assertTrue(resolver.contains("\"textures/juggler_god/\" + ordinaryPath"));
        assertTrue(resolver.contains("? dedicated : ordinary"));
        String slot=Files.readString(ROOT.resolve("fabric/src/main/java/jp/pirijuggler/fabric/ui/SlotScreen.java"));
        String world=Files.readString(ROOT.resolve("fabric/src/main/java/jp/pirijuggler/fabric/render/WorldCabinetRenderer.java"));
        assertTrue(slot.contains("JugglerGodAssets.texture(view.machineType(),path)"));
        assertTrue(world.contains("JugglerGodAssets.texture(state.machineType()"));
        assertEquals("juggler_god_bet",PiriSounds.resolveForMachine("JUGGLER_GOD","bet",id->id.equals("juggler_god_bet")));
        assertEquals("juggler_god_bet",PiriSounds.resolveForMachine("JUGGLER_GOD_EXTREME","bet",id->id.equals("juggler_god_bet")));
        assertEquals("bet",PiriSounds.resolveForMachine("JUGGLER","bet",id->true));
        assertEquals("bet",PiriSounds.resolveForMachine("SKILL_STOP","bet",id->true));
        assertEquals("bet",PiriSounds.resolveForMachine("JUGGLER_GOD","bet",id->false));
        String ui=Files.readString(ROOT.resolve("fabric/src/main/java/jp/pirijuggler/fabric/ui/SlotUi.java"));
        assertTrue(ui.contains("juggler_god_god_freeze"));
        assertTrue(ui.contains("juggler_god_god_stop_"));
        assertTrue(ui.contains("juggler_god_god_bonus_start"));
        assertTrue(ui.contains("juggler_god_god_bonus_end"));
        assertTrue(ui.contains("juggler_god_god_big_bgm"));
    }
    @Test void hyperDogWorldReelsWrapAcrossAllPhysicalStripSeams() {
        // WorldCabinetRenderer renders five rows around a fractional position;
        // this intentionally asks for indices outside [0,20] at both seams.
        for(var reel:jp.pirijuggler.common.reel.Reel.values()){
            int r=reel.ordinal();
            for(int index=-44;index<=65;index++){
                String expected=jp.pirijuggler.common.reel.HyperDogReelControl
                        .icon(reel,Math.floorMod(index,21)).name().toLowerCase(Locale.ROOT);
                assertEquals(expected,UiConstants.symbol("HYPER_DOG",r,index),
                        "world renderer index="+index+" reel="+reel);
            }
        }
        assertEquals(UiConstants.symbol("HYPER_DOG",0,20),
                UiConstants.symbol("HYPER_DOG",0,-1));
        assertEquals(UiConstants.symbol("HYPER_DOG",1,0),
                UiConstants.symbol("HYPER_DOG",1,21));
    }
    @Test void sevenSegmentGeometryAndInactiveAlphaContract(){assertEquals(7,SevenSegment.RECTANGLES.length);assertArrayEquals(new int[]{8,32,24,8},SevenSegment.RECTANGLES[6]);for(int n=0;n<10;n++)for(int s=0;s<7;s++)assertEquals(SevenSegment.DIGITS[n].indexOf('A'+s)>=0,SevenSegment.active((char)('0'+n),s));assertTrue(SevenSegment.active('-',6));}
}
