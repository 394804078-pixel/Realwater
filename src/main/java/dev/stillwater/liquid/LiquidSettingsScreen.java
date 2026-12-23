package dev.stillwater.liquid;

import net.minecraft.client.gui.DrawContext;
import net.minecraft.client.gui.screen.Screen;
import net.minecraft.client.gui.widget.ButtonWidget;
import net.minecraft.client.gui.widget.SliderWidget;
import net.minecraft.text.Text;

import java.util.Locale;
import java.util.function.IntConsumer;
import java.util.function.IntFunction;

import static dev.stillwater.liquid.LiquidSettings.*;

/** F7. Draft values remain local until Save is pressed. */
public final class LiquidSettingsScreen extends Screen {
    private boolean auto=automatic;
    private int level=density, cap=limit, volume=dose;
    private int left, top, span;
    private boolean compute;
    private SliderWidget resolution;
    private ButtonWidget mode;

    public LiquidSettingsScreen() { super(label("title")); }

    private static Text label(String key,Object... args) {
        return Text.translatable("stillwater.panel."+key,args);
    }
    private static String fmt(int n) {return String.format(Locale.ROOT,"%,d",n);}

    private int selected() {return estimate(auto,level,cap,volume);}

    @Override protected void init() {
        compute=gpuAvailable();
        span=Math.min(334,width-40);
        left=(width-span)/2;
        top=(height-224)/2;
        int half=(span-4)/2;
        mode=addDrawableChild(ButtonWidget.builder(Text.empty(),b->{
            auto=!auto; refresh();
        }).dimensions(left,top+49,span,20).build());
        mode.active=compute;

        resolution=slider(72,MIN_RES,MAX_RES,level,n->level=n,
                n->label("density",fmt(samplesPerBlock(n)),n*2));
        slider(95,1,MAX_CAP/MIN_CAP,Math.round((float)cap/MIN_CAP),n->cap=n*MIN_CAP,
                n->label("cap",fmt(compute?n*MIN_CAP:ParticleVolume.CPU_LIMIT))).active=compute;
        slider(118,1,150,volume,n->volume=n,n->label("amount",n));

        addDrawableChild(ButtonWidget.builder(label("reset"),b->{
            auto=true; level=DEFAULT_RES; cap=DEFAULT_CAP; volume=DEFAULT_DOSE;
            clearAndInit();
        }).dimensions(left,top+190,half,20).build());
        addDrawableChild(ButtonWidget.builder(label("save"),b->commit(false))
                .dimensions(left+half+4,top+190,span-half-4,20).build());
        addDrawableChild(ButtonWidget.builder(label("restart"),b->commit(true))
                .dimensions(left,top+166,span,20).build()).active=LiquidController.current()!=null;
        refresh();
    }

    private void refresh() {
        mode.setMessage(label(compute ? (auto?"auto":"custom") : "cpu"));
        resolution.active=compute&&!auto;
        resolution.setMessage(label("density",fmt(samplesPerBlock(auto||!compute?selected():level)),
                (auto||!compute?selected():level)*2));
    }

    private SliderWidget slider(int y,int low,int high,int initial,IntConsumer setter,IntFunction<Text> msg) {
        return addDrawableChild(new SliderWidget(left,top+y,span,20,msg.apply(initial),
                Math.clamp((initial-low)/(double)(high-low),0.,1.)) {
            private int current() {return (int)Math.round(low+value*(high-low));}
            @Override protected void updateMessage(){setMessage(msg.apply(current()));}
            @Override protected void applyValue(){setter.accept(current()); refresh();}
        });
    }

    private void commit(boolean restart) {
        configure(auto,level,cap,volume);
        boolean ok=save();
        if(restart) LiquidController.clear();
        close();
        if(client!=null) client.inGameHud.setOverlayMessage(label(!ok?"error":restart?"removed":"saved"),false);
    }

    @Override public void renderBackground(DrawContext c,int mouseX,int mouseY,float delta) {
        c.fill(0,0,width,height,0x72030b12);
        c.fillGradient(left-12,top,left+span+12,top+222,0xf2112330,0xf209131f);
        c.drawBorder(left-12,top,span+24,222,0xff355366);
        c.fill(left-11,top+1,left+span+11,top+3,0xff65dfdc);
    }

    private void right(DrawContext c,Text line,int y,int color) {
        c.drawTextWithShadow(textRenderer,line,left+span-textRenderer.getWidth(line),top+y,color);
    }

    @Override public void render(DrawContext c,int mouseX,int mouseY,float delta) {
        super.render(c,mouseX,mouseY,delta);
        int r=selected();
        int max=compute ? cap : ParticleVolume.CPU_LIMIT;
        int count=Math.min(max,volume*samplesPerBlock(r));
        c.drawTextWithShadow(textRenderer,title,left,top+12,0xfffafcff);
        right(c,Text.literal(compute?"GPU  /  FLIP":"CPU  /  FLIP"),12,0xff87dace);
        c.drawTextWithShadow(textRenderer,label("preview",fmt(count)),left,top+28,0xff80efe4);
        var current=LiquidController.current();
        if(current!=null) right(c,label("live",fmt(current.size())),28,0xffc3d9e6);
        c.fill(left,top+41,left+span,top+44,0xff243f52);
        c.fill(left,top+41,left+Math.round(span*(float)count/max),top+44,0xff65dfdc);
        String note=!compute ? "compat" : (!auto&&r<level || volume*samplesPerBlock(r)>max ? "fitted" :
                current==null ? "hint":"next");
        c.drawCenteredTextWithShadow(textRenderer,label(note),width/2,top+147,0xffb8d2de);
    }
}
