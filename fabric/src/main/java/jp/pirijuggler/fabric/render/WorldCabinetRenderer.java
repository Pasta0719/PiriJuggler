package jp.pirijuggler.fabric.render;

import jp.pirijuggler.fabric.PiriJugglerClient;
import jp.pirijuggler.fabric.network.RemoteMachineViewState;
import jp.pirijuggler.fabric.ui.UiConstants;
import jp.pirijuggler.fabric.ui.JugglerGodAssets;
import jp.pirijuggler.fabric.ui.HyperDogLampGeometry;
import jp.pirijuggler.fabric.ui.SlotLayout;
import jp.pirijuggler.fabric.ui.SettingHintTexture;
import net.fabricmc.fabric.api.client.rendering.v1.WorldRenderContext;
import net.fabricmc.fabric.api.client.rendering.v1.WorldRenderEvents;
import net.minecraft.client.MinecraftClient;
import net.minecraft.client.font.TextRenderer;
import net.minecraft.client.render.*;
import net.minecraft.util.Identifier;
import net.minecraft.util.math.Box;
import net.minecraft.util.math.Vec3d;
import org.joml.Matrix4f;

import java.util.Locale;

/**
 * Phase13 external cabinet renderer.
 * Geometry/layout is mapped directly from SlotLayout.CABINET (290,205,1340,835).
 */
public final class WorldCabinetRenderer {
    private static final double MAX_DISTANCE_SQ = 32.0 * 32.0;
    private static final int FULL_LIGHT = LightmapTextureManager.MAX_LIGHT_COORDINATE;
    private static final Identifier WHITE = Identifier.of("piri", "textures/world/white.png");
    private static final Identifier LAMP_ON = Identifier.of("piri", "textures/lamp/piri_chance_on.png");
    private static final Identifier LAMP_OFF = Identifier.of("piri", "textures/lamp/piri_chance_off.png");

    private static final double CAB_X=290, CAB_Y=205, CAB_W=1340, CAB_H=835;
    private static long metricWindow=System.nanoTime(),metricFrames,metricNanos;private static double lastFps,lastFrameMs;

    private WorldCabinetRenderer(){}

    public static void register(){ WorldRenderEvents.AFTER_ENTITIES.register(WorldCabinetRenderer::render); }

    public static double measuredFps(){return lastFps;}
    public static double measuredFrameMs(){return lastFrameMs;}
    private static void render(WorldRenderContext context){
        long metricStart=System.nanoTime();
        MinecraftClient client=MinecraftClient.getInstance();
        if(client.world==null||context.world()==null||context.camera()==null||context.consumers()==null)return;
        Vec3d camera=context.camera().getPos();
        String dimension=context.world().getRegistryKey().getValue().toString();
        long now=System.nanoTime();

        for(RemoteMachineViewState state:PiriJugglerClient.remoteMachines().liveViews()){
            if(!MachineWorldRendererRegistry.hasRenderer(state.machineType()))continue;
            if(!state.dimension().isEmpty()&&!dimension.equals(state.dimension()))continue;
            double ax=state.x()+.5,ay=state.y()+.5,az=state.z()+.5;
            double dx=camera.x-ax,dy=camera.y-ay,dz=camera.z-az;
            if(dx*dx+dy*dy+dz*dz>MAX_DISTANCE_SQ)continue;

            var basis=CabinetPlacement.basis(state.x(),state.y(),state.z(),state.facing());
            if(context.frustum()!=null){
                var c=basis.center();
                if(!context.frustum().isVisible(new Box(c.x()-1,c.y()-1,c.z()-1,c.x()+1,c.y()+1,c.z()+1)))continue;
            }
            draw(context,state,basis,camera,now,client);
        }
        long end=System.nanoTime();metricFrames++;metricNanos+=end-metricStart;
        long span=end-metricWindow;if(span>=1_000_000_000L){lastFps=metricFrames*1_000_000_000.0/span;lastFrameMs=metricFrames==0?0:metricNanos/1_000_000.0/metricFrames;metricFrames=0;metricNanos=0;metricWindow=end;}
    }

    private static void drawPachinko(VertexConsumerProvider consumers,RemoteMachineViewState state,CabinetPlacement.Basis basis,Vec3d camera,MinecraftClient client){
        quad(consumers,WHITE,basis,camera,0,0,CabinetPlacement.WIDTH,CabinetPlacement.HEIGHT,0,UiConstants.color("CABINET_EDGE"),0,0,1,1);
        quad(consumers,WHITE,basis,camera,0,0,CabinetPlacement.WIDTH-.02,CabinetPlacement.HEIGHT-.02,.0008,UiConstants.color("CABINET_BG"),0,0,1,1);
        localText(consumers,client.textRenderer,basis,camera,0,.34,"PACHINKO",.0030f,UiConstants.color("DISPLAY_WHITE"),true);
        boolean right="RIGHT".equals(state.pachinkoSide())||"RIGHT_KURUN".equals(state.pachinkoSide());
        boolean left="LEFT".equals(state.pachinkoSide())||"LEFT_KURUN".equals(state.pachinkoSide());
        if(!left&&!right)return;
        double t=Math.max(0.0,Math.min(1.0,(System.currentTimeMillis()-state.pachinkoStartTime())/1800.0));
        long seed=state.pachinkoSeed();double phase=((seed>>>8)&1023)/1023.0*Math.PI*2.0;
        double centerX=right?.22:-.22;
        double radius=.18*(1.0-.55*t);double angle=phase+t*Math.PI*4.0;
        double bx=centerX+Math.cos(angle)*radius;double by=.02+Math.sin(angle)*radius*.72;
        boolean win=right?state.pachinkoOutcome().startsWith("WIN_"):"V".equals(state.pachinkoOutcome());
        if(t>=.92){bx=win?centerX:centerX+(right?-.20:.20);by=-.13;}
        quad(consumers,WHITE,basis,camera,bx,by,.045,.045,.004,0xfff4f4f4,0,0,1,1);
        String result=right?(win?state.pachinkoOutcome().substring(4):"OUT"):(win?"V":"OUT");
        localText(consumers,client.textRenderer,basis,camera,centerX,-.28,result,.0028f,UiConstants.color("DISPLAY_WHITE"),true);
    }

    private static void draw(WorldRenderContext context,RemoteMachineViewState state,
                             CabinetPlacement.Basis basis,Vec3d camera,long now,MinecraftClient client){
        var consumers=context.consumers();
        if("PACHINKO".equals(state.machineType())){drawPachinko(consumers,state,basis,camera,client);return;}
        // The world-facing HYPER_DOG must match its dedicated Fabric GUI,
        // not fall through to JUGGLER's burgundy cabinet / cream reels.
        boolean hyperDog="HYPER_DOG".equals(state.machineType());
        final int hyperEdge=0xff817a95,hyperCabinet=0xff302f41;
        final int hyperReel=0xff11121d,hyperPanel=0xff101824,hyperOff=0xff25242c;

        // Compact public data lamp above the cabinet.
        double dataY=CabinetPlacement.HEIGHT/2.0+.125;
        quad(consumers,WHITE,basis,camera,0,dataY,CabinetPlacement.WIDTH,.20,.0010,hyperDog?hyperEdge:UiConstants.color("CABINET_EDGE"),0,0,1,1);
        quad(consumers,WHITE,basis,camera,0,dataY,CabinetPlacement.WIDTH-.015,.185,.0016,hyperDog?hyperPanel:UiConstants.color("DISPLAY_BG"),0,0,1,1);
        quad(consumers,WHITE,basis,camera,.11,dataY,.006,.165,.0020,UiConstants.color("BUTTON_METAL_DARK"),0,0,1,1);

        if("HYPER_DOG".equals(state.machineType())){
            long rush=state.rushCount(),hyper=state.hyperCount(),all=rush+hyper;
            String combined=all<=0||state.totalGames()<=0?"1/---":
                    "1/"+Math.max(1,Math.round(state.totalGames()/(double)all));
            // Same public counters and odds as owner GUI and Shift+click.
            localText(consumers,client.textRenderer,basis,camera,-.44,dataY+.052,"RUSH",.0023f,UiConstants.color("DISPLAY_BIG"),false);
            localText(consumers,client.textRenderer,basis,camera,-.44,dataY-.020,Long.toString(rush),.0029f,UiConstants.color("DISPLAY_WHITE"),false);
            localText(consumers,client.textRenderer,basis,camera,-.08,dataY+.052,"HYPER",.0022f,UiConstants.color("DISPLAY_REG"),false);
            localText(consumers,client.textRenderer,basis,camera,-.08,dataY-.020,Long.toString(hyper),.0029f,UiConstants.color("DISPLAY_WHITE"),false);
            localText(consumers,client.textRenderer,basis,camera,.20,dataY+.052,"合算",.0022f,UiConstants.color("DISPLAY_GREEN"),false);
            localText(consumers,client.textRenderer,basis,camera,.20,dataY-.020,combined,.00255f,UiConstants.color("DISPLAY_WHITE"),false);
        }else{
            localText(consumers,client.textRenderer,basis,camera,-.45,dataY+.055,"BIG",.00245f,UiConstants.color("DISPLAY_BIG"),false);
            localText(consumers,client.textRenderer,basis,camera,-.23,dataY+.055,Long.toString(state.bigCount()),.00285f,UiConstants.color("DISPLAY_WHITE"),false);
            localText(consumers,client.textRenderer,basis,camera,-.45,dataY-.015,"REG",.00245f,UiConstants.color("DISPLAY_REG"),false);
            localText(consumers,client.textRenderer,basis,camera,-.23,dataY-.015,Long.toString(state.regCount()),.00285f,UiConstants.color("DISPLAY_WHITE"),false);
            long bonusTotal=state.bigCount()+state.regCount();
            String combined=bonusTotal==0?"1/---":String.format(Locale.ROOT,"1/%.1f",state.totalGames()/(double)bonusTotal);
            localText(consumers,client.textRenderer,basis,camera,.31,dataY+.050,"合算",.00205f,UiConstants.color("DISPLAY_GREEN"),true);
            localText(consumers,client.textRenderer,basis,camera,.31,dataY-.018,combined,.00285f,UiConstants.color("DISPLAY_WHITE"),true);
        }

        // HYPER_DOG keeps its own cabinet GUI geometry,
        // but must not exceed the same physical one-block width as JUGGLER.
        // Apply the horizontal fit only after drawing the unchanged data lamp.
        // The outer cabinet and every inner piece use the same fitted basis.
        if(hyperDog)
            basis=CabinetPlacement.fitWideFaceToBlock(
                    basis,jp.pirijuggler.fabric.ui.HyperDogCabinetState.cabinetRect().w(),CAB_W);
        boolean jugglerGod=isJugglerGod(state.machineType());
        if(hyperDog){
            SlotLayout.Rect body=jp.pirijuggler.fabric.ui.HyperDogCabinetState.cabinetRect();
            rect(consumers,WHITE,basis,camera,body.x(),body.y(),body.w(),body.h(),0,
                    hyperEdge,0,0,1,1);
            rect(consumers,WHITE,basis,camera,body.x()+4,body.y()+4,body.w()-8,body.h()-8,.0006,
                    hyperCabinet,0,0,1,1);
        }else{
            quad(consumers,WHITE,basis,camera,0,0,CabinetPlacement.WIDTH,CabinetPlacement.HEIGHT,0,
                    jugglerGod?UiConstants.color("CABINET_EDGE_LIGHT"):UiConstants.color("CABINET_EDGE"),0,0,1,1);
            if(jugglerGod){
                double innerW=CabinetPlacement.WIDTH-.015,innerH=CabinetPlacement.HEIGHT-.015;
                double bandH=innerH/5.0;
                int[] gold={
                        UiConstants.color("JUGGLER_GOD_GOLD_TOP"),
                        UiConstants.color("JUGGLER_GOD_GOLD_MID"),
                        UiConstants.color("JUGGLER_GOD_GOLD_MID"),
                        UiConstants.color("JUGGLER_GOD_GOLD_LOW"),
                        UiConstants.color("JUGGLER_GOD_GOLD_BOTTOM")
                };
                for(int i=0;i<5;i++){
                    double cy=innerH/2.0-bandH/2.0-i*bandH;
                    quad(consumers,WHITE,basis,camera,0,cy,innerW,bandH+.001,.0006,gold[i],0,0,1,1);
                }
                quad(consumers,WHITE,basis,camera,0,innerH/2.0-.030,innerW-.030,.015,.0008,
                        UiConstants.color("JUGGLER_GOD_GOLD_HIGHLIGHT"),0,0,1,1);
            }else{
                quad(consumers,WHITE,basis,camera,0,0,CabinetPlacement.WIDTH-.015,CabinetPlacement.HEIGHT-.015,.0006,
                        UiConstants.color("SKILL_STOP".equals(state.machineType())||"NO_LCD".equals(state.machineType())?"SKILL_STOP_CABINET_BG":"CABINET_BG"),0,0,1,1);
            }
        }

        // SlotScreen reel separator: (670,300)-(1570,690), mapped inside CABINET.
        boolean godBlackout=state.godFreeze();
        rect(consumers,WHITE,basis,camera,670,300,900,390,.0010,
                godBlackout?0xff111111:hyperDog?hyperEdge:UiConstants.color("REEL_SEPARATOR"),0,0,1,1);

        for(int reel=0;reel<3;reel++){
            int x=670+315*reel;
            int reelBg=hyperDog?hyperReel:isJugglerGod(state.machineType())
                    ?UiConstants.color("JUGGLER_GOD_REEL_BG")
                    :UiConstants.color("REEL_BG");
            // NO_LCD omen tint with the eye-stop judgement flash on
            // top, same colours and timing as the seated screen (see
            // NoLcdOmenTint / NoLcdFlash).
            if("NO_LCD".equals(state.machineType())&&!godBlackout)
                reelBg=state.noLcdReelBackground(reel,now,reelBg);
            rect(consumers,WHITE,basis,camera,x,300,270,390,.0015,
                    godBlackout?0xff141414:reelBg,0,0,1,1);

            double phase=state.phase(reel,now);
            int middle=(int)Math.floor(phase);
            double fraction=phase-middle;
            for(int row=-2;row<=2;row++){
                String symbol=UiConstants.symbol(state.machineType(),reel,middle+row);
                boolean wide=symbol.equals("seven")||symbol.equals("bar")||("NO_LCD".equals(state.machineType())&&(symbol.equals("red7")||symbol.equals("blue7")||symbol.equals("strong_bar")));
                boolean godMachine=isJugglerGod(state.machineType());
                boolean godLarge=symbol.equals("seven")||symbol.equals("grape")||symbol.equals("replay");
                boolean hyperSpecial=hyperDog&&(symbol.equals("red7")||symbol.equals("rainbow7")||symbol.equals("bar"));
                double boxW=hyperDog?(hyperSpecial?166:130):godMachine?(symbol.equals("bar")?230:godLarge?230:130):(wide?230:130);
                double boxH=hyperDog?(hyperSpecial?166:130):godMachine?(symbol.equals("bar")?150:godLarge?150:130):(symbol.equals("bar")||symbol.equals("strong_bar")?150:130);
                double sy=430+(row-fraction)*130-(boxH-130)/2.0;
                double sw=boxW,sh=boxH;
                if(godMachine||hyperDog){
                    var size=JugglerGodAssets.textureSize(state.machineType(),"symbols/"+symbol+".png");
                    double fit=Math.min(boxW/size.width(),boxH/size.height());
                    sw=size.width()*fit;sh=size.height()*fit;
                    sy+=(boxH-sh)/2.0;
                }
                symbolTint(consumers,basis,camera,state.machineType(),symbol,x+(270-sw)/2.0,sy,sw,sh,300,690,
                        godBlackout?0xff202020:0xffffffff);
            }

            if(godBlackout&&state.godRevealed(reel,now)){
                double boxW=230,boxH=150;
                var size=JugglerGodAssets.textureSize(state.machineType(),"symbols/bar.png");
                double fit=Math.min(boxW/size.width(),boxH/size.height());
                double sw=size.width()*fit,sh=size.height()*fit;
                symbolTint(consumers,basis,camera,state.machineType(),"bar",x+(270-sw)/2.0,420+(boxH-sh)/2.0,sw,sh,300,690,0xffffffff);
            }
        }

        if(hyperDog){
            // The spectator view shares the single left CHANCE geometry.
            // No server-side lottery or hidden state is inferred here.
            var chance=HyperDogLampGeometry.announcement(0);
            boolean chanceLit=state.lampVisible(now);
            drawWorldChance(consumers,basis,camera,chance,chanceLit,client.textRenderer);
            String[] labels={"RUSH","HYPER","CZ"};
            for(int i=0;i<3;i++){
                var left=HyperDogLampGeometry.left(i);
                drawHyperDogLamp(consumers,basis,camera,left,false,hyperOff);
                textCentered(consumers,client.textRenderer,basis,camera,
                        left.frame().x()+left.frame().w()/2.0,left.frame().y()+10,
                        labels[i],1.45f,0xffa29eb1);
                drawHyperDogLamp(consumers,basis,camera,
                        HyperDogLampGeometry.right(i),false,hyperOff);
            }
            rect(consumers,WHITE,basis,camera,356,575,272,132,.0025,0xff0a0c16,0,0,1,1);
        }else{
            // PIRI CHANCE lamp, NO_LCD included: it blinks during the
            // omen-entry reverse spin and otherwise follows the server
            // lamp state (see RemoteMachineViewState.lampVisible).
            Identifier lamp=state.lampVisible(now)
                    ?JugglerGodAssets.texture(state.machineType(),"lamp/piri_chance_on.png")
                    :JugglerGodAssets.texture(state.machineType(),"lamp/piri_chance_off.png");
            if(isJugglerGod(state.machineType())){
                double boxW=300,boxH=170;
                var size=JugglerGodAssets.textureSize(state.machineType(),"lamp/piri_chance_"+(state.lampVisible(now)?"on":"off")+".png");
                double fit=Math.min(boxW/size.width(),boxH/size.height());
                double lw=size.width()*fit,lh=size.height()*fit;
                rect(consumers,lamp,basis,camera,350+(boxW-lw)/2.0,390+(boxH-lh)/2.0,lw,lh,.0025,0xffffffff,0,0,1,1);
            }else{
                rect(consumers,lamp,basis,camera,350,390,300,170,.0025,0xffffffff,0,0,1,1);
            }
        }

        if(isJugglerGod(state.machineType())){
            var hint=jp.pirijuggler.fabric.ui.SlotLayout.SETTING_HINT;
            int frame=SettingHintTexture.frame(state.settingHintColor());
            rect(consumers,SettingHintTexture.ATLAS,basis,camera,
                    hint.x(),hint.y(),hint.w(),hint.h(),.0025,0xffffffff,
                    0,frame/9.0f,1,(frame+1)/9.0f);
        }
        if(state.skillChallengeTexture()!=null){
            var box=jp.pirijuggler.fabric.ui.SlotLayout.SKILL_CHALLENGE;
            var size=JugglerGodAssets.textureSize(state.machineType(),state.skillChallengeTexture());
            double fit=Math.min(box.w()/(double)size.width(),box.h()/(double)size.height());
            double w=size.width()*fit,h=size.height()*fit;
            rect(consumers,JugglerGodAssets.texture(state.machineType(),state.skillChallengeTexture()),basis,camera,
                    box.x()+(box.w()-w)/2,box.y()+(box.h()-h)/2,w,h,.0025,0xffffffff,0,0,1,1);
        }
        // Exact status panel: (670,710,900,95), but only public remote fields.
        rect(consumers,WHITE,basis,camera,670,710,900,95,.0012,hyperDog?hyperPanel:UiConstants.color("DISPLAY_BG"),0,0,1,1);
        text(consumers,client.textRenderer,basis,camera,690,725,"CREDIT",2.0f,UiConstants.color("TEXT_MAIN"));
        text(consumers,client.textRenderer,basis,camera,690,758,Long.toString(state.credit()),3.0f,UiConstants.color("TEXT_MAIN"));
        text(consumers,client.textRenderer,basis,camera,1086,725,"PAY",2.0f,UiConstants.color("TEXT_MAIN"));
        text(consumers,client.textRenderer,basis,camera,1086,758,Long.toString(state.pay()),3.0f,UiConstants.color("TEXT_MAIN"));

        if("REPLAY_READY".equals(state.gameState()))
            textCentered(consumers,client.textRenderer,basis,camera,1050,816,"REPLAY",2.0f,UiConstants.color("TEXT_MAIN"));
        if("NO_LCD".equals(state.machineType())){
            symbolTint(consumers,basis,camera,state.machineType(),"blue7",1390,820,150,58,820,878,
                    state.noLcdBlueStockLamp()?0xffffffff:0xff2e2e2e);
            // No phase/remaining text on the no-LCD cabinet (see SlotScreen).
        }else if(!"NONE".equals(state.bonusMode()))
            textCentered(consumers,client.textRenderer,basis,camera,1090,816,
                    "SKILL_STOP".equals(state.machineType())?"残り "+state.skillRemaining()+"G":"COUNT "+state.bonusCount(),2.0f,UiConstants.color("TEXT_MAIN"));

        // Match visible cabinet controls from the real SlotScreen. Decorative only in world view.
        int buttonTint=hyperDog?0xffb8495a:UiConstants.color("BUTTON_RED");
        control(consumers,basis,camera,440,860,150,100,"BET",client.textRenderer,buttonTint);
        stopButton(consumers,basis,camera,720,865,180,110,"LEFT",client.textRenderer,buttonTint);
        stopButton(consumers,basis,camera,990,865,180,110,"CENTER",client.textRenderer,buttonTint);
        stopButton(consumers,basis,camera,1260,865,180,110,"RIGHT",client.textRenderer,buttonTint);
    }

    /**
     * Match the exact GUI lamp dimensions. The lens and light sit inside two
     * successive dark borders, so ON and OFF both retain visible negative space.
     * The world plane uses four progressively front-facing layers.
     */
    private static void drawHyperDogLamp(VertexConsumerProvider c,CabinetPlacement.Basis b,
                                         Vec3d cam,HyperDogLampGeometry.Layers l,
                                         boolean lit,int lightColor){
        drawLampRect(c,b,cam,l.frame(),.00240,0xff404454);
        drawLampRect(c,b,cam,l.gasket(),.00265,0xff0b0e18);
        drawLampRect(c,b,cam,l.lens(),.00285,0xff34303b);
        drawLampRect(c,b,cam,l.emitter(),.00305,lit?lightColor:0xff29242c);
        if(lit){
            SlotLayout.Rect e=l.emitter();
            int pad=Math.max(2,e.w()/10);
            int top=e.y()+Math.max(1,e.h()/8);
            int bottom=Math.min(e.y()+e.h()-1,top+Math.max(1,e.h()/7));
            if(e.w()>pad*2&&bottom>top)
                rect(c,WHITE,b,cam,e.x()+pad,top,e.w()-pad*2,bottom-top,.0032,0x55ffffff,0,0,1,1);
        }
    }

    /** Low-overdraw five-petal flower: same 70px lens and colors as the GUI.
     *  Ellipses use only seven horizontal strips, avoiding a high-cost mesh. */
    private static void drawWorldChance(VertexConsumerProvider c,CabinetPlacement.Basis b,
                                        Vec3d cam,HyperDogLampGeometry.Layers l,
                                        boolean lit,TextRenderer tr){
        worldChanceBand(c,b,cam,l.frame(),14,.00240,0xffaaa6b7);
        worldChanceBand(c,b,cam,l.gasket(),11,.00265,0xff14131f);
        worldChanceBand(c,b,cam,l.lens(),8,.00285,lit?0xfff7ca80:0xff60566f);
        worldChanceBand(c,b,cam,l.emitter(),4,.00305,lit?0xffca7936:0xff251f32);
        var r=l.frame();
        int edge=lit?0xffffdc99:0xff756c88;
        rect(c,WHITE,b,cam,r.x()+25,r.y()+10,r.w()-50,1,.00320,edge,0,0,1,1);
        rect(c,WHITE,b,cam,r.x()+25,r.y()+r.h()-11,r.w()-50,1,.00320,edge,0,0,1,1);
        textCentered(c,tr,b,cam,r.x()+r.w()/2.0,r.y()+16,
                "CHANCE",3.25f,lit?0xfffff5e5:0xffa9a0ba);
    }

    private static void worldChanceBand(VertexConsumerProvider c,CabinetPlacement.Basis b,
                                        Vec3d cam,SlotLayout.Rect r,int cut,
                                        double depth,int color){
        int x=r.x(),y=r.y(),w=r.w(),h=r.h();
        int chamfer=Math.min(cut,Math.min(w/2-1,h/2-1));
        rect(c,WHITE,b,cam,x,y+chamfer,w,h-2*chamfer,depth,color,0,0,1,1);
        for(int row=0;row<chamfer;row++){
            int inset=chamfer-row;
            rect(c,WHITE,b,cam,x+inset,y+row,w-2*inset,1,depth,color,0,0,1,1);
            rect(c,WHITE,b,cam,x+inset,y+h-row-1,w-2*inset,1,depth,color,0,0,1,1);
        }
    }

    private static void drawLampRect(VertexConsumerProvider c,CabinetPlacement.Basis b,
                                     Vec3d cam,SlotLayout.Rect r,double depth,int color){
        rect(c,WHITE,b,cam,r.x(),r.y(),r.w(),r.h(),depth,color,0,0,1,1);
    }

    private static void control(VertexConsumerProvider c,CabinetPlacement.Basis b,Vec3d cam,
                                double x,double y,double w,double h,String label,TextRenderer tr,int buttonTint){
        rect(c,WHITE,b,cam,x,y,w,h,.0012,UiConstants.color("BUTTON_METAL_DARK"),0,0,1,1);
        insetRect(c,b,cam,x,y,w,h,5,.0020,buttonTint);
        textCentered(c,tr,b,cam,x+w/2,y+h/2-9,label,2.0f,UiConstants.color("TEXT_MAIN"));
    }

    private static void stopButton(VertexConsumerProvider c,CabinetPlacement.Basis b,Vec3d cam,
                                   double x,double y,double w,double h,String label,TextRenderer tr,int buttonTint){
        double s=88;
        rect(c,WHITE,b,cam,x+(w-s)/2,y+(h-s)/2,s,s,.0012,UiConstants.color("BUTTON_METAL"),0,0,1,1);
        rect(c,WHITE,b,cam,x+(w-76)/2,y+(h-76)/2,76,76,.0020,buttonTint,0,0,1,1);
        textCentered(c,tr,b,cam,x+w/2,y+h+12,label,2.0f,UiConstants.color("TEXT_MAIN"));
    }

    private static void insetRect(VertexConsumerProvider c,CabinetPlacement.Basis b,Vec3d cam,
                                  double x,double y,double w,double h,double inset,double depth,int color){
        rect(c,WHITE,b,cam,x+inset,y+inset,w-inset*2,h-inset*2,depth,color,0,0,1,1);
    }

    private static void symbol(VertexConsumerProvider c,CabinetPlacement.Basis b,Vec3d cam,String machineType,String symbol,
                               double x,double y,double w,double h,double clipTop,double clipBottom){
        symbolTint(c,b,cam,machineType,symbol,x,y,w,h,clipTop,clipBottom,0xffffffff);
    }

    private static void symbolTint(VertexConsumerProvider c,CabinetPlacement.Basis b,Vec3d cam,String machineType,String symbol,
                                   double x,double y,double w,double h,double clipTop,double clipBottom,int tint){
        double y0=Math.max(y,clipTop), y1=Math.min(y+h,clipBottom);
        if(y1<=y0)return;
        float v0=(float)((y0-y)/h),v1=(float)((y1-y)/h);
        rect(c,JugglerGodAssets.texture(machineType,"symbols/"+symbol+".png"),b,cam,x,y0,w,y1-y0,.0025,tint,0,v0,1,v1);
    }

    private static void rect(VertexConsumerProvider c,Identifier tex,CabinetPlacement.Basis b,Vec3d cam,
                             double sx,double sy,double sw,double sh,double depth,int color,
                             float u0,float v0,float u1,float v1){
        double cx=((sx-CAB_X)+sw/2.0)/CAB_W*CabinetPlacement.WIDTH-CabinetPlacement.WIDTH/2.0;
        double cy=CabinetPlacement.HEIGHT/2.0-((sy-CAB_Y)+sh/2.0)/CAB_H*CabinetPlacement.HEIGHT;
        quad(c,tex,b,cam,cx,cy,sw/CAB_W*CabinetPlacement.WIDTH,sh/CAB_H*CabinetPlacement.HEIGHT,depth,color,u0,v0,u1,v1);
    }

    private static void quad(VertexConsumerProvider consumers,Identifier texture,CabinetPlacement.Basis basis,Vec3d camera,
                             double cx,double cy,double width,double height,double depth,int color,
                             float u0,float v0,float u1,float v1){
        var layer=depth==0?basis:new CabinetPlacement.Basis(
                basis.center().add(basis.front().scale(depth)),basis.front(),basis.right(),basis.up());
        double l=cx-width/2,r=cx+width/2,bt=cy-height/2,t=cy+height/2;
        var p0=relative(CabinetPlacement.point(layer,l,bt),camera);
        var p1=relative(CabinetPlacement.point(layer,r,bt),camera);
        var p2=relative(CabinetPlacement.point(layer,r,t),camera);
        var p3=relative(CabinetPlacement.point(layer,l,t),camera);
        var n=basis.front();
        VertexConsumer vc=consumers.getBuffer(RenderLayer.getEntityCutoutNoCull(texture));
        vertex(vc,p0,n,color,u0,v1);vertex(vc,p1,n,color,u1,v1);vertex(vc,p2,n,color,u1,v0);vertex(vc,p3,n,color,u0,v0);
    }

    private static void vertex(VertexConsumer vc,CabinetPlacement.Vec p,CabinetPlacement.Vec n,int color,float u,float v){
        vc.vertex((float)p.x(),(float)p.y(),(float)p.z())
                .color(color>>>16&255,color>>>8&255,color&255,color>>>24&255)
                .texture(u,v).overlay(OverlayTexture.DEFAULT_UV).light(FULL_LIGHT)
                .normal((float)n.x(),(float)n.y(),(float)n.z());
    }

    private static void text(VertexConsumerProvider c,TextRenderer tr,CabinetPlacement.Basis b,Vec3d cam,
                             double sx,double sy,String value,float screenScale,int color){
        text0(c,tr,b,cam,sx,sy,value,screenScale,color,false);
    }

    private static void textCentered(VertexConsumerProvider c,TextRenderer tr,CabinetPlacement.Basis b,Vec3d cam,
                                     double sx,double sy,String value,float screenScale,int color){
        text0(c,tr,b,cam,sx,sy,value,screenScale,color,true);
    }

    private static void text0(VertexConsumerProvider consumers,TextRenderer tr,CabinetPlacement.Basis b,Vec3d cam,
                              double sx,double sy,String value,float screenScale,int color,boolean centered){
        double lx=(sx-CAB_X)/CAB_W*CabinetPlacement.WIDTH-CabinetPlacement.WIDTH/2.0;
        double ly=CabinetPlacement.HEIGHT/2.0-(sy-CAB_Y)/CAB_H*CabinetPlacement.HEIGHT;
        float scale=(float)(screenScale*CabinetPlacement.WIDTH/CAB_W);
        var origin=CabinetPlacement.point(b,lx,ly).add(b.front().scale(.0035));
        CabinetPlacement.Vec t=relative(origin,cam);
        CabinetPlacement.Vec r=b.right();
        CabinetPlacement.Vec u=b.up();
        CabinetPlacement.Vec f=b.front();
        Matrix4f m=new Matrix4f().identity();
        m.m00((float)(r.x()*scale)).m01((float)(r.y()*scale)).m02((float)(r.z()*scale));
        m.m10((float)(-u.x()*scale)).m11((float)(-u.y()*scale)).m12((float)(-u.z()*scale));
        m.m20((float)f.x()).m21((float)f.y()).m22((float)f.z());
        m.m30((float)t.x()).m31((float)t.y()).m32((float)t.z());
        float x=centered?-tr.getWidth(value)/2f:0;
        tr.draw(value,x,0,color,false,m,consumers,TextRenderer.TextLayerType.NORMAL,0,FULL_LIGHT);
    }

    private static void localText(VertexConsumerProvider consumers,TextRenderer tr,CabinetPlacement.Basis b,Vec3d cam,
                                  double lx,double ly,String value,float scale,int color,boolean centered){
        var origin=CabinetPlacement.point(b,lx,ly).add(b.front().scale(.0040));
        CabinetPlacement.Vec t=relative(origin,cam);
        CabinetPlacement.Vec r=b.right();
        CabinetPlacement.Vec u=b.up();
        CabinetPlacement.Vec f=b.front();
        Matrix4f m=new Matrix4f().identity();
        m.m00((float)(r.x()*scale)).m01((float)(r.y()*scale)).m02((float)(r.z()*scale));
        m.m10((float)(-u.x()*scale)).m11((float)(-u.y()*scale)).m12((float)(-u.z()*scale));
        m.m20((float)f.x()).m21((float)f.y()).m22((float)f.z());
        m.m30((float)t.x()).m31((float)t.y()).m32((float)t.z());
        float x=centered?-tr.getWidth(value)/2f:0;
        tr.draw(value,x,0,color,false,m,consumers,TextRenderer.TextLayerType.NORMAL,0,FULL_LIGHT);
    }

    private static CabinetPlacement.Vec relative(CabinetPlacement.Vec p,Vec3d cam){
        return new CabinetPlacement.Vec(p.x()-cam.x,p.y()-cam.y,p.z()-cam.z);
    }
    private static boolean isJugglerGod(String type){return "JUGGLER_GOD".equals(type)||"JUGGLER_GOD_EXTREME".equals(type);}
}
