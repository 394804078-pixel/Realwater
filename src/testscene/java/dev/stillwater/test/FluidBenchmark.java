package dev.stillwater.test;

import dev.stillwater.liquid.LiquidController;
import dev.stillwater.liquid.LiquidSettings;
import net.fabricmc.fabric.api.client.rendering.v1.WorldRenderEvents;
import net.minecraft.client.MinecraftClient;
import net.minecraft.util.math.Vec3d;
import org.lwjgl.opengl.GL11;
import org.slf4j.LoggerFactory;

import java.io.IOException;
import java.io.UncheckedIOException;
import java.nio.file.Files;
import java.nio.file.StandardOpenOption;
import java.util.Arrays;
import java.util.Locale;

/** Opt-in integrated frame-pacing benchmark. No synchronous GPU reads during a sample. */
final class FluidBenchmark {
    private final int[] levels;
    private final double[] times=new double[30000], steps=new double[30000];
    private int index, frames, ticks;
    private final boolean pour;
    private boolean starting=true, collecting;
    private long warm, start, previous;
    private double simStart;
    private final String file;

    FluidBenchmark(String spec) {
        String[] parts=spec.split(":");
        pour=parts[0].equals("jetbench") || parts[0].equals("nearbench");
        file=parts[0]+".csv";
        levels=parts.length==1 ? new int[]{6,7,8,9,10,11,12,13,14,15} :
                Arrays.stream(parts[1].split(",")).mapToInt(Integer::parseInt).toArray();
        WorldRenderEvents.END.register(ctx -> render());
    }

    boolean near() {return file.equals("nearbench.csv");}

    void tick(MinecraftClient client) {
        if (index>=levels.length) return;
        if(starting) {
            int r=levels[index];
            if(index==0){
                var f=client.getFramebuffer();
                LoggerFactory.getLogger("StillwaterTest").info("Benchmark {}x{} {} {}",f.textureWidth,f.textureHeight,
                        GL11.glGetString(GL11.GL_RENDERER),GL11.glGetString(GL11.GL_VERSION));
                write("res,particles,lost,frames,mean_fps,p50_ms,p95_ms,p99_ms,max_ms,gt40,gt50,step_p50_ms,simulation_speed",true);
            }
            LiquidController.clear();
            int cap=Math.min(LiquidSettings.MAX_CAP,Math.max(LiquidSettings.DEFAULT_CAP,72*LiquidSettings.samplesPerBlock(r)));
            // Level zero tests the actual automatic quality selector.
            LiquidSettings.configure(r==0,r,cap,72);
            if(pour) LiquidController.pour(client.world,new Vec3d(.5,-58.5,.5),72);
            else LiquidController.fill(client.world,new Vec3d(-3.5,-58.8,2),8,1.5f,6);
            starting=false;
            warm=System.nanoTime();
            ticks=0;
        }
        var volume=LiquidController.current();
        if(volume==null || volume.gpu()==null) throw new IllegalStateException("GPU benchmark requires compute shaders");
        if(!collecting && volume.seconds()>(pour ? 4.7 : 1.25) && (System.nanoTime()-warm)>1_500_000_000L) {
            collecting=true;
            start=previous=System.nanoTime();
            simStart=volume.seconds();
            frames=0;
        }
        if(collecting && ++ticks%28==3) LiquidController.impact(new Vec3d(.5,-59.85,5),4.15f,2.5f);
        if (!collecting || System.nanoTime()-start < 5_500_000_000L) return;
        collecting=false;
        double real=(previous-start)*1e-9;
        Arrays.sort(times,0,frames);
        Arrays.sort(steps,0,frames);
        int over40=0,over50=0;
        for(int i=0;i<frames;i++){if(times[i]>40) over40++; if(times[i]>50) over50++;}
        String line=String.format(Locale.ROOT,"%d,%d,%d,%d,%.1f,%.2f,%.2f,%.2f,%.2f,%d,%d,%.2f,%.3f",
                volume.resolution(),volume.size(),volume.escaped(),frames,frames/real,
                times[frames/2],times[frames*95/100],times[frames*99/100],times[frames-1],over40,over50,
                steps[frames/2],(volume.seconds()-simStart)/real);
        LoggerFactory.getLogger("StillwaterTest").info("FPS sweep {}",line);
        write(line,false);
        if (++index>=levels.length) client.scheduleStop();
        starting=true;
    }

    private void render(){
        if (!collecting || frames>=times.length) return;
        var v=LiquidController.current();
        if (v==null) return;
        long now=System.nanoTime();
        times[frames]=(now-previous)*1.e-6;
        steps[frames++]=v.stepMicros()*.001;
        previous=now;
    }

    private void write(String text,boolean truncate) {
        try {
            Files.writeString(MinecraftClient.getInstance().runDirectory.toPath().resolve(file),text+"\n",
                    StandardOpenOption.CREATE,truncate?StandardOpenOption.TRUNCATE_EXISTING:StandardOpenOption.APPEND);
        } catch(IOException ex){throw new UncheckedIOException(ex);}
    }
}
