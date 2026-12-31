package jp.pirijuggler.fabric.ui;

import jp.pirijuggler.common.protocol.PacketType;
import java.util.List;

public final class SlotLayout {
    public record Rect(int x,int y,int w,int h) { public boolean contains(double px,double py){return px>=x&&px<x+w&&py>=y&&py<y+h;} }
    public record Control(String name,Rect rect,PacketType action) {}
    public record Viewport(double scale,double x,double y) {
        public static Viewport fit(double width,double height){double s=Math.min(width/1920,height/1080);return new Viewport(s,(width-1920*s)/2,(height-1080*s)/2);}
        public double logicalX(double px){return (px-x)/scale;} public double logicalY(double py){return (py-y)/scale;}
        // GUI-scaled screen coordinates for DrawContext.enableScissor.
        // MC 1.21 enableScissor does NOT re-apply the current matrix; it
        // only multiplies by the window scale factor. The viewport
        // translate+scale maps logical coordinates to these same GUI
        // coordinates, so the clip must be transformed exactly once,
        // here. Passing logical coordinates instead clips the reels
        // away whenever the viewport scale is not 1.
        public Rect clip(Rect r){int left=(int)Math.floor(x+r.x*scale),top=(int)Math.floor(y+r.y*scale);return new Rect(left,top,(int)Math.ceil(x+(r.x+r.w)*scale)-left,(int)Math.ceil(y+(r.y+r.h)*scale)-top);}
    }
    public static final Rect DATA=new Rect(20,12,1880,270);
    public static final Rect DATA_LEFT=new Rect(18,325,275,430);
    public static final Rect DATA_RIGHT=new Rect(1645,325,257,430);
    public static final Rect CABINET=new Rect(290,205,1340,835), LAMP=new Rect(350,390,300,170), REELS=new Rect(670,300,900,390), STATUS=new Rect(670,710,900,95);
    public static final Rect SETTING_HINT=new Rect(392,572,216,90);
    public static final Rect SKILL_CHALLENGE=new Rect(410,580,180,140);
    public static final List<Control> CONTROLS=List.of(
        new Control("BET",new Rect(440,860,150,100),PacketType.SPACE_ACTION),
        new Control("LEVER",new Rect(300,780,130,260),PacketType.SPACE_ACTION),
        new Control("LEFT",new Rect(720,865,180,110),PacketType.STOP_LEFT),
        new Control("CENTER",new Rect(990,865,180,110),PacketType.STOP_CENTER),
        new Control("RIGHT",new Rect(1260,865,180,110),PacketType.STOP_RIGHT),
        new Control("LOAN",new Rect(1664,780,220,55),PacketType.LOAN),
        new Control("INSERT",new Rect(1664,845,220,55),PacketType.INSERT_MEDALS),
        new Control("CASH OUT",new Rect(1664,910,220,65),PacketType.CASH_OUT));
    private SlotLayout(){}
}
