package dev.stillwater.liquid;

import net.fabricmc.loader.api.FabricLoader;
import org.lwjgl.opengl.GL11;
import org.slf4j.LoggerFactory;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.Arrays;
import java.util.Locale;
import java.util.Properties;

/** Persistent user choices. Automatic tuning only changes density between domains. */
public final class LiquidSettings {
    private static final Path FILE = FabricLoader.getInstance().getConfigDir().resolve("stillwater-liquid.properties");
    public static final int MIN_CAP=16384, MAX_CAP=2097152;
    public static final int MIN_RES=3, MAX_RES=16;
    public static final int DEFAULT_CAP=1638400, DEFAULT_RES=14, DEFAULT_DOSE=72;
    static boolean gpuFailed;
    static int limit=DEFAULT_CAP, density=DEFAULT_RES, dose=DEFAULT_DOSE;
    static boolean automatic=true;
    private static int suggested, surface=1600;
    private static final double[] frames=new double[72];
    private static int samples, good;
    private static ParticleVolume last;
    private static double lastP95;
    private static long baselineLast;
    private static int baselineFrames;
    private static double baselineMs;

    private LiquidSettings() {}

    public static boolean gpuAvailable() {
        return !gpuFailed && !Boolean.getBoolean("stillwater.cpu") && GpuFlip.supported();
    }

    /** Rolling cost of the existing world before a new simulation starts. */
    static void idleFrame() {
        long now=System.nanoTime();
        double ms=(now-baselineLast)*1e-6;
        baselineLast=now;
        if(ms<.05 || ms>85) return;
        baselineMs+=(ms-baselineMs)/Math.min(60,++baselineFrames);
    }

    static int observed() {
        String card=String.valueOf(GL11.glGetString(GL11.GL_RENDERER)).toLowerCase(Locale.ROOT);
        boolean desktop3060=card.contains("rtx 3060") && !card.contains("laptop");
        // Keep a render margin for the RK4 transport and the two refraction
        // interfaces. Only promote density once a completed pour has headroom.
        int model=desktop3060 ? 10 : card.contains("rtx") || card.contains("radeon rx") ? 8 : 5;
        if(suggested>0) model=suggested;
        if(desktop3060 && baselineFrames>=35) {
            if(baselineMs>18.2) model=Math.min(model,8);
            else if(baselineMs>10.) model=Math.min(model,9);
            else if(baselineMs>6.5) model=Math.min(model,11);
        }
        return model;
    }

    public static int samplesPerBlock(int r) { return 8*r*r*r; }

    static int fit(int requested,int cap,float blocks) {
        int r=requested;
        while(r>MIN_RES && blocks*samplesPerBlock(r)>cap) r--;
        return r;
    }

    static int estimate(boolean auto, int level, int cap, float volume) {
        if (!gpuAvailable()) return FlipSolver.RES;
        int requested=level;
        if(auto) {
            int target=observed();
            float budget=DEFAULT_DOSE*samplesPerBlock(target);
            requested=Math.min(MAX_RES,Math.min(target+3,(int)Math.floor(Math.cbrt(budget/(8.*Math.max(.125f,volume)))+.0001)));
            requested=Math.max(MIN_RES,requested);
        }
        return fit(requested,cap,volume);
    }

    static int chooseResolution(float volume) { return estimate(automatic,density,limit,volume); }
    static int surfaceWidth() { return automatic ? surface : 1600; }
    public static double frameP95(){ return lastP95; }

    static void observe(double elapsed,ParticleVolume v) {
        if (v!=last) { samples=good=0; last=v; }
        if (elapsed<.0001 || elapsed>=.10 || v.seconds()<1 || v.remaining()>0 && v.size()<v.remaining()*2) return;
        frames[samples++]=elapsed*1000.;
        if (samples!=frames.length) return;
        Arrays.sort(frames);
        samples=0;
        lastP95=frames[(int)(.95*frames.length)];
        if(!automatic) return;
        double median=frames[frames.length/2];
        if (lastP95>21. || median>17.35) {
            surface=Math.max(960,surface-160);
            good=0;
            // Work scales with volume. Bound each decrease relative to the
            // current simulation, so a long frame spike cannot keep reducing it.
            int target=observed();
            if(v.stepMicros()>5400 && v.size()>DEFAULT_DOSE*samplesPerBlock(target)*.78) {
                double work=Math.min(1.,Math.min(16.4/median,8500./v.stepMicros()));
                int fit=(int)Math.floor(v.resolution()*Math.cbrt(work));
                int next=Math.clamp(fit,v.resolution()-3,v.resolution()-1);
                suggested=Math.max(MIN_RES,Math.min(target,next));
            }
        } else if(lastP95<15.8 && median<11.9 && ++good>=2) {
            good=0;
            if(surface<1600) surface=Math.min(1600,surface+160);
            else if(v.remaining()==0 && v.size()>=DEFAULT_DOSE*samplesPerBlock(observed())*.70)
                suggested=Math.min(DEFAULT_RES,observed()+1);
        } else if(lastP95>16.5) good=0;
    }

    static void forgetVolume(){ last=null; samples=good=0; baselineLast=0; }

    /** Stored values are bounded even if edited outside the game. */
    public static void configure(boolean auto,int level,int cap,int blocks) {
        automatic=auto;
        density=Math.clamp(level,MIN_RES,MAX_RES);
        limit=Math.clamp(cap,MIN_CAP,MAX_CAP);
        dose=Math.clamp(blocks,1,150);
        if (!auto) surface=1600;
        samples=good=0;
    }

    private static int read(Properties p,String key,int fallback) {
        try { return Integer.parseInt(p.getProperty(key,"").trim()); }
        catch (NumberFormatException ex) {return fallback;}
    }

    static void load() {
        if (!Files.isRegularFile(FILE)) return;
        Properties p=new Properties();
        try (var in=Files.newBufferedReader(FILE)) {
            p.load(in);
            configure(!"false".equalsIgnoreCase(p.getProperty("automatic")),read(p,"resolution",DEFAULT_RES),
                    read(p,"maxParticles",DEFAULT_CAP),read(p,"bucketVolume",DEFAULT_DOSE));
        } catch(IOException|IllegalArgumentException ex) {
            LoggerFactory.getLogger("Stillwater").warn("Unable to read particle settings",ex);
        }
    }

    static boolean save() {
        Properties p=new Properties();
        p.setProperty("automatic",Boolean.toString(automatic));
        p.setProperty("resolution",Integer.toString(density));
        p.setProperty("maxParticles",Integer.toString(limit));
        p.setProperty("bucketVolume",Integer.toString(dose));
        try {
            Files.createDirectories(FILE.getParent());
            try(var out=Files.newBufferedWriter(FILE)) {
                p.store(out,"Stillwater FLIP: particles per block = (2 * resolution)^3");
            }
            return true;
        } catch(IOException ex) {
            LoggerFactory.getLogger("Stillwater").warn("Unable to save particle settings",ex);
            return false;
        }
    }
}
