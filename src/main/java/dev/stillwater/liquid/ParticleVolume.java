package dev.stillwater.liquid;

import net.minecraft.client.world.ClientWorld;
import net.minecraft.entity.Entity;
import net.minecraft.util.math.BlockPos;
import net.minecraft.util.math.Vec3d;

import static org.lwjgl.opengl.GL31.*;
import java.util.HashMap;
import java.util.Map;
import java.util.concurrent.ConcurrentLinkedQueue;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.function.Consumer;

import static dev.stillwater.liquid.CollisionField.*;

/**
 * A single bounded FLIP domain. The render thread owns GPU steps. On systems
 * without compute shaders, a worker publishes CPU snapshots under frameLock.
 */
public final class ParticleVolume implements AutoCloseable {
    public static final int CPU_LIMIT = 32768;
    public static final float FLUX = 13.4f;
    private static final int PARTICLE_STRIDE = 6;
    public final BlockPos origin;
    private final CollisionField terrain = new CollisionField();
    private final Map<Integer, Vec3d> lastEntity = new HashMap<>();
    private final ConcurrentLinkedQueue<Consumer<LiquidEngine>> commands = new ConcurrentLinkedQueue<>();
    private final ExecutorService worker = Executors.newSingleThreadExecutor(r -> {
        Thread thread = new Thread(r, "Stillwater-3D");
        thread.setDaemon(true);
        return thread;
    });
    private final AtomicBoolean busy = new AtomicBoolean();
    private final float[] frame;
    private final GpuFlip gpu;
    private final int limit, resolution, perCube;
    private final float timestep;
    private final Object frameLock = new Object();
    private volatile boolean closed;
    private volatile int requested;
    private volatile int completed;
    private volatile int particles, escaped, remaining;
    private volatile Throwable failure;
    private double clock;
    private long lastFrame;
    private FlipSolver solver;
    private float sx, sy, sz, fractional;
    private int emitCount;
    private int ticks;
    private int uploaded = -1;
    private CpuSurface surface;
    private CpuSurface.Mesh published,writing;
    private float[] writeFrame;
    private float alpha;
    private volatile long stepMicros;

    ParticleVolume(ClientWorld world, BlockPos origin, float expectedVolume) {
        this.origin = origin;
        GpuFlip candidate = null;
        int r = LiquidSettings.chooseResolution(expectedVolume);
        if (LiquidSettings.gpuAvailable()) {
            try {
                candidate = new GpuFlip(r, LiquidSettings.limit);
            } catch(RuntimeException ex) {
                org.slf4j.LoggerFactory.getLogger("Stillwater").warn("Using CPU particle solver", ex);
                LiquidSettings.gpuFailed = true;
            }
        }
        gpu = candidate;
        limit = gpu == null ? CPU_LIMIT : LiquidSettings.limit;
        resolution = gpu == null ? FlipSolver.RES : r;
        perCube = 8*resolution*resolution*resolution;
        frame = gpu == null ? new float[CPU_LIMIT * PARTICLE_STRIDE] : null;
        timestep = gpu == null ? FlipSolver.STEP : 1f/60f;
        if (gpu != null) gpu.setTimeStep(timestep);
        org.slf4j.LoggerFactory.getLogger("Stillwater").info("FLIP domain {} / {} particles per block / cap {}",
                gpu == null ? "CPU" : "GPU", perCube, limit);
        updateTerrain(world);
    }

    public boolean contains(Vec3d p, float margin) {
        double x=p.x-origin.getX(), y=p.y-origin.getY(), z=p.z-origin.getZ();
        return x >= margin && x < W-margin && y >= margin && y < H-margin && z >= margin && z < L-margin;
    }

    public int size() { return particles; }
    public int escaped() { return escaped; }
    public int remaining() { return remaining; }
    public double seconds() { return completed * (double)timestep; }
    public int limit(){ return limit; }
    public int resolution(){ return resolution; }
    public int perCube(){ return perCube; }
    public GpuFlip gpu(){return gpu;}
    OpticalField optics(){return terrain.optics;}
    public long stepMicros() { return stepMicros; }

    void updateWorld(ClientWorld world) {
        if ((ticks++ & 1) == 0) updateTerrain(world);
        for (Entity e : world.getEntities()) {
            if (e.isSpectator() || e.isRemoved() || !contains(e.getPos(), 0)) continue;
            var p = e.getPos();
            Vec3d old = lastEntity.put(e.getId(), p);
            if (old == null || p.squaredDistanceTo(old) > 9) continue;
            float a = Math.max(.12f, e.getWidth()*.55f);
            float b = Math.max(.12f, e.getHeight()*.55f);
            float dx = (float)((p.x-old.x)*20), dy = (float)((p.y-old.y)*20), dz = (float)((p.z-old.z)*20);
            if (dx*dx+dy*dy+dz*dz < .01f) continue;
            float x = (float)(p.x-origin.getX()), y = (float)(p.y-origin.getY())+b, z = (float)(p.z-origin.getZ());
            commands.add(s -> s.displace(x,y,z,a,b,a,dx,dy,dz));
        }
        if ((ticks & 63) == 0) lastEntity.keySet().removeIf(id -> world.getEntityById(id) == null);
    }

    void updateTerrain(ClientWorld world) {
        int[] blocks = terrain.read(world, origin);
        if (blocks != null) commands.add(s -> s.terrain(blocks));
    }

    void pour(Vec3d source, float volume) {
        commands.add(s -> {
            sx = (float)(source.x-origin.getX());
            sy = (float)(source.y-origin.getY());
            sz = (float)(source.z-origin.getZ());
            emitCount = Math.min(limit-s.size(), Math.round(volume*perCube));
            fractional = 0;
        });
    }

    void fill(Vec3d min, float width, float height, float length) {
        commands.add(s -> s.fill((float)(min.x-origin.getX()), (float)(min.y-origin.getY()),
                (float)(min.z-origin.getZ()), width, height, length));
    }

    void stop() { commands.add(s -> emitCount = 0); }
    void blow(Vec3d center, float strength, float radius) {
        commands.add(s -> s.burst((float)(center.x-origin.getX()),(float)(center.y-origin.getY()),
                (float)(center.z-origin.getZ()), strength, radius));
    }

    boolean scoop(Vec3d eye, Vec3d look, double reach) {
        double ex = eye.x-origin.getX(), ey = eye.y-origin.getY(), ez = eye.z-origin.getZ();
        if(gpu!=null) {
            boolean hit=gpu.scoop((float)ex,(float)ey,(float)ez,(float)look.x,(float)look.y,(float)look.z,(float)reach);
            if(hit) stop();
            return hit;
        }
        double closest = reach;
        int hit = -1;
        float x0, y0, z0;
        synchronized (frameLock) {
            for (int j = 3; j < particles*PARTICLE_STRIDE; j += PARTICLE_STRIDE) {
                double dx = frame[j]-ex, dy = frame[j+1]-ey, dz = frame[j+2]-ez;
                double d = dx*look.x + dy*look.y + dz*look.z;
                if (d > .01 && d < closest && dx*dx+dy*dy+dz*dz-d*d <= .18) {
                    hit = j; closest = d;
                }
            }
            if (hit == -1) return false;
            x0=frame[hit]; y0=frame[hit+1]; z0=frame[hit+2];
        }
        commands.add(s -> {
            s.drain(x0,y0,z0,1.65f);
            if ((x0-sx)*(x0-sx)+(z0-sz)*(z0-sz)<3) emitCount = 0;
        });
        return true;
    }

    void advance(boolean hold, float speed) {
        if (failure != null) throw new IllegalStateException("Liquid worker failed", failure);
        long now = System.nanoTime();
        if (lastFrame == 0 || hold) lastFrame = now;
        double elapsed = Math.clamp((now-lastFrame)*1e-9, 0., .10);
        lastFrame = now;
        // Drop excess wall time rather than growing an unbounded physics backlog.
        clock = Math.min(completed+(gpu==null?4.0:2.0), clock + elapsed*speed/timestep);
        requested = (int)clock;
        if (closed || hold) return;
        if (gpu!=null) {
            if (particles>2000) LiquidSettings.observe(elapsed, this);
            while(completed<requested) {
                singleStep(gpu);
                particles=gpu.size();
                escaped=gpu.escaped();
                remaining=emitCount;
                stepMicros=gpu.stepMicros();
                completed++;
            }
            alpha=(float)(clock-completed);
        } else if (requested > completed && busy.compareAndSet(false,true)) worker.execute(this::integrate);
    }

    private void singleStep(LiquidEngine engine) {
        Consumer<LiquidEngine> cmd;
        while ((cmd = commands.poll()) != null) cmd.accept(engine);
        if (emitCount > 0) {
            fractional += FLUX*perCube*timestep;
            int n = Math.min((int)fractional, emitCount);
            fractional -= n;
            int emitted=engine.jet(sx,sy,sz,n,FLUX);
            emitCount -= emitted;
            if (emitted==0 && engine.size()>=limit) emitCount=0;
        }
        if (engine == gpu) gpu.step(completed + 1 == requested);
        else engine.step();
    }

    private void integrate() {
        try {
            if (solver == null) {
                solver = new FlipSolver(W, H, L, CPU_LIMIT);
                surface=new CpuSurface(solver);
                published=new CpuSurface.Mesh();
                writing=new CpuSurface.Mesh();
                writeFrame=new float[frame.length];
            }
            while (!closed && completed < requested) {
                long begin = System.nanoTime();
                singleStep(solver);
                solver.snapshot(writeFrame);
                surface.build(writeFrame,solver.size(),writing);
                synchronized (frameLock) {
                    System.arraycopy(writeFrame,0,frame,0,solver.size()*PARTICLE_STRIDE);
                    var previous=published;
                    published=writing;
                    writing=previous;
                    particles = solver.size();
                    escaped = solver.escaped();
                    remaining = emitCount;
                    completed++;
                }
                long us = (System.nanoTime()-begin)/1000;
                stepMicros = stepMicros == 0 ? us : (7*stepMicros+us)/8;
            }
        } catch (Throwable t) {
            failure = t;
        } finally {
            busy.set(false);
        }
    }

    /** Copy positions only on a new simulation step. Interpolate on the GPU between steps. */
    int uploadMesh(int vertices,int quads,int lastCount) {
        synchronized (frameLock) {
            alpha = Math.clamp((float)(clock - completed - .30), 0, 1);
            if (uploaded == completed) return lastCount;
            uploaded = completed;
            glBindBuffer(GL_TEXTURE_BUFFER,vertices);
            glBufferData(GL_TEXTURE_BUFFER,published.vertices,GL_STREAM_DRAW);
            glBindBuffer(GL_TEXTURE_BUFFER,quads);
            glBufferData(GL_TEXTURE_BUFFER,published.indices,GL_STREAM_DRAW);
            return published.quads*6;
        }
    }
    public float alpha() { return alpha; }
    public void invalidateUpload() { uploaded = -1; }

    @Override public void close() {
        closed = true;
        if (gpu!=null) gpu.close();
        commands.clear();
        worker.shutdownNow();
    }
}
