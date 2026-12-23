package dev.stillwater.liquid;

import org.lwjgl.opengl.GL;

import java.io.IOException;
import java.io.InputStream;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.HashMap;
import java.util.List;
import java.util.Map;

import static org.lwjgl.opengl.GL43.*;

/**
 * Sparse, staggered-grid FLIP on OpenGL compute. The grid address map is dense
 * but node data and pressure equations only exist where the water lives.
 * A second sparse pass builds a connected isosurface once per simulation
 * step. Neither particle positions nor mesh data cross the CPU on a frame.
 */
public final class GpuFlip implements LiquidEngine, AutoCloseable {
    static final int W=32,H=24,L=32;
    private static final int PARTICLES=15, FLUID=18, ALL_NODES=21;
    private static final int BINDINGS=9;
    private static final int PARTICLE_BYTES=48;
    private static final int BARRIER=GL_SHADER_STORAGE_BARRIER_BIT | GL_COMMAND_BARRIER_BIT;
    private final int[] buffers=new int[BINDINGS];
    private final int[] savedBuffers=new int[BINDINGS];
    private final long[] savedStart=new long[BINDINGS],savedSize=new long[BINDINGS];
    private final List<Kernel> kernels=new ArrayList<>();
    private Kernel reset,start,move,prefix,sort,expand,scatter,normalize,divergence,pressure,project,gather,scoop;
    private Kernel centers,trajectory,shell,film,volume,curtain,wave,level,net,relax;
    private int history;
    private final int capacity,res;
    private final int[] dims;
    private final int[] counts=new int[33];
    private final float[] seed=new float[3],blast=new float[4],drain=new float[4];
    private final int[] seedSize=new int[3];
    private final float[] body=new float[3],size=new float[3],motion=new float[3];
    private int spawn, mode, tick, active, lost;
    private int iterations=14;
    private float flux, reach, flip=.815f;
    private float dt=1f/60f;
    private float surfaceElapsed;
    private int[] terrain;
    private final int[] readback=new int[3], timestamps=new int[6];
    private final long[] ready=new long[3];
    private int write;
    private long micros;
    private int oldShader, oldSsbo, oldDispatch, oldWrite;
    private boolean closed;

    public static boolean supported() {
        return GL.getCapabilities().OpenGL43 && glGetInteger(GL_MAX_COMPUTE_SHADER_STORAGE_BLOCKS)>=BINDINGS
                && glGetInteger(GL_MAX_SHADER_STORAGE_BUFFER_BINDINGS)>=BINDINGS;
    }

    public GpuFlip(int gridResolution,int particleCap) {
        if (!supported()) throw new IllegalStateException("OpenGL 4.3 with 9 compute buffer slots is required");
        res=gridResolution;
        capacity=particleCap;
        if(res<3 || res>16 || capacity<1024 || capacity>2_097_152)
            throw new IllegalArgumentException("Invalid GPU simulation size");
        dims=new int[]{W*res+4,H*res+4,L*res+4};
        int cells=dims[0]*dims[1]*dims[2];
        long max=glGetInteger64(GL_MAX_SHADER_STORAGE_BLOCK_SIZE);
        long nodes=4L*capacity+1;
        if (max<Math.max(4L*cells,nodes*32L) || glGetInteger(GL_MAX_TEXTURE_BUFFER_SIZE)<2*nodes)
            throw new IllegalArgumentException("Requested FLIP buffers exceed hardware limits");
        save();
        try {
            reset=new Kernel("reset"); start=new Kernel("start"); move=new Kernel("move");
            prefix=new Kernel("prefix"); sort=new Kernel("sort");
            expand=new Kernel("expand"); scatter=new Kernel("scatter"); normalize=new Kernel("normalize");
            divergence=new Kernel("divergence"); pressure=new Kernel("pressure");
            project=new Kernel("project"); gather=new Kernel("gather"); scoop=new Kernel("scoop");
            centers=new Kernel("centers"); trajectory=new Kernel("trajectory");
            shell=new Kernel("shell"); film=new Kernel("film"); volume=new Kernel("volume");
            curtain=new Kernel("curtain"); wave=new Kernel("wave"); level=new Kernel("level");
            net=new Kernel("net"); relax=new Kernel("relax");
            buffers[0]=allocate(PARTICLE_BYTES*(long)capacity,false);
            buffers[1]=allocate(PARTICLE_BYTES*(long)capacity,false);
            buffers[2]=allocate(counts.length*4L,true);
            buffers[3]=allocate(cells*4L,true);
            buffers[4]=allocate(nodes*32L,false);
            buffers[5]=allocate(nodes*32L,false);
            buffers[6]=allocate((capacity+1L)*48L,false);
            buffers[7]=allocate(nodes*4L,false);
            history=allocate((cells+3L)/4*4,true);
            // Terrain masks, two half-block bin arrays, then four samples
            // per horizontal axis for mass, film, load and two wave states.
            buffers[8]=allocate((long)W*H*L*4*(1+2*8+7*16),true);
            for(int i=0;i<3;i++) {
                readback[i]=allocate(counts.length*4L,false);
                timestamps[i*2]=glGenQueries();
                timestamps[i*2+1]=glGenQueries();
            }
        } catch(RuntimeException e) {
            close();
            throw e;
        } finally {
            restore();
        }
    }

    private int allocate(long bytes,boolean clear) {
        int buffer=glGenBuffers();
        glBindBuffer(GL_SHADER_STORAGE_BUFFER,buffer);
        glBufferData(GL_SHADER_STORAGE_BUFFER,bytes,GL_DYNAMIC_COPY);
        if(glGetBufferParameteri64(GL_SHADER_STORAGE_BUFFER,GL_BUFFER_SIZE)!=bytes) {
            glDeleteBuffers(buffer);
            throw new IllegalStateException("Not enough memory for a " + bytes + " byte liquid buffer");
        }
        if(clear) glClearBufferData(GL_SHADER_STORAGE_BUFFER,GL_R32UI,GL_RED_INTEGER,GL_UNSIGNED_INT,(java.nio.ByteBuffer)null);
        return buffer;
    }

    private void save() {
        oldShader=glGetInteger(GL_CURRENT_PROGRAM);
        oldSsbo=glGetInteger(GL_SHADER_STORAGE_BUFFER_BINDING);
        oldDispatch=glGetInteger(GL_DISPATCH_INDIRECT_BUFFER_BINDING);
        oldWrite=glGetInteger(GL_COPY_WRITE_BUFFER_BINDING);
        for(int i=0;i<BINDINGS;i++){
            savedBuffers[i]=glGetIntegeri(GL_SHADER_STORAGE_BUFFER_BINDING,i);
            if(savedBuffers[i]!=0) {
                savedStart[i]=glGetInteger64i(GL_SHADER_STORAGE_BUFFER_START,i);
                savedSize[i]=glGetInteger64i(GL_SHADER_STORAGE_BUFFER_SIZE,i);
            }
        }
    }

    private void bind(){
        for(int i=0;i<BINDINGS;i++) glBindBufferBase(GL_SHADER_STORAGE_BUFFER,i,buffers[i]);
        glBindBuffer(GL_DISPATCH_INDIRECT_BUFFER,buffers[2]);
    }

    private void restore(){
        glUseProgram(oldShader);
        for(int i=0;i<BINDINGS;i++) {
            if (savedBuffers[i]==0 || savedSize[i]<=0) glBindBufferBase(GL_SHADER_STORAGE_BUFFER,i,savedBuffers[i]);
            else glBindBufferRange(GL_SHADER_STORAGE_BUFFER,i,savedBuffers[i],savedStart[i],savedSize[i]);
        }
        glBindBuffer(GL_SHADER_STORAGE_BUFFER,oldSsbo);
        glBindBuffer(GL_DISPATCH_INDIRECT_BUFFER,oldDispatch);
        glBindBuffer(GL_COPY_WRITE_BUFFER,oldWrite);
    }

    @Override public int size(){ return active; }
    @Override public int escaped(){ return lost; }
    public int surfaceBuffer(){ return buffers[5]; }
    public int quadBuffer(){ return buffers[6]; }
    public int drawCommand(){ return buffers[2]; }
    public int resolution(){ return res; }
    public long stepMicros(){ return micros; }
    public void setIterations(int n){ iterations=Math.clamp(n,6,32); }
    public void setTimeStep(float t){ dt=t; }
    public void setFlipRatio(float ratio){ flip=Math.clamp(ratio,0f,1f); }

    @Override public void terrain(int[] masks) {
        if(masks.length!=W*H*L) throw new IllegalArgumentException("Invalid terrain");
        terrain=masks;
    }

    @Override public int fill(float x,float y,float z,float width,float height,float length) {
        mode=2;
        seed[0]=x; seed[1]=y; seed[2]=z;
        seedSize[0]=Math.max(1,Math.round(width*res*2));
        seedSize[1]=Math.max(1,Math.round(height*res*2));
        seedSize[2]=Math.max(1,Math.round(length*res*2));
        spawn=Math.min(capacity,seedSize[0]*seedSize[1]*seedSize[2]);
        return spawn;
    }

    @Override public int jet(float x,float y,float z,int count,float rate) {
        if(mode==2) return 0;
        mode=1;
        seed[0]=x; seed[1]=y; seed[2]=z;
        flux=rate;
        spawn=Math.min(capacity,count);
        return spawn;
    }

    @Override public void burst(float x,float y,float z,float strength,float radius) {
        blast[0]=x; blast[1]=y; blast[2]=z; blast[3]=strength;
        reach=radius;
    }

    @Override public void displace(float x,float y,float z,float rx,float ry,float rz,float dx,float dy,float dz) {
        if (dx*dx+dy*dy+dz*dz<motion[0]*motion[0]+motion[1]*motion[1]+motion[2]*motion[2]) return;
        body[0]=x;body[1]=y;body[2]=z;
        size[0]=rx;size[1]=ry;size[2]=rz;
        motion[0]=dx;motion[1]=dy;motion[2]=dz;
    }

    @Override public int drain(float x,float y,float z,float radius) {
        drain[0]=x;drain[1]=y;drain[2]=z;drain[3]=radius;
        return 0;
    }

    /** Synchronous readback only for explicit bucket picking and tests, never the draw loop. */
    public boolean scoop(float x,float y,float z,float dx,float dy,float dz,float limit) {
        save();
        try {
            bind();
            glBindBuffer(GL_SHADER_STORAGE_BUFFER,buffers[2]);
            float[] dst={limit};
            glBufferSubData(GL_SHADER_STORAGE_BUFFER,40L,dst);
            scoop.use();
            glUniform3f(scoop.loc("eye"),x,y,z);
            glUniform3f(scoop.loc("look"),dx,dy,dz);
            // The preceding CPU write touched the indirect command buffer.
            // Dispatch conservatively. The kernel reads the live count.
            glDispatchCompute((capacity+127)/128,1,1);
            glMemoryBarrier(BARRIER);
            glMemoryBarrier(GL_BUFFER_UPDATE_BARRIER_BIT);
            glGetBufferSubData(GL_SHADER_STORAGE_BUFFER,40L,dst);
            if(dst[0]>=limit) return false;
            drain(x+dx*dst[0],y+dy*dst[0],z+dz*dst[0],1.65f);
            return true;
        } finally {restore();}
    }

    private void poll() {
        for(int i=0;i<ready.length;i++) {
            if(ready[i]==0) continue;
            int status=glClientWaitSync(ready[i],0,0L);
            if(status!=GL_ALREADY_SIGNALED && status!=GL_CONDITION_SATISFIED) continue;
            glDeleteSync(ready[i]); ready[i]=0;
            glBindBuffer(GL_SHADER_STORAGE_BUFFER,readback[i]);
            glGetBufferSubData(GL_SHADER_STORAGE_BUFFER,0L,counts);
            active=counts[0];
            lost=counts[7];
            long elapsed=glGetQueryObjectui64(timestamps[i*2+1],GL_QUERY_RESULT)
                    -glGetQueryObjectui64(timestamps[i*2],GL_QUERY_RESULT);
            if(elapsed>0) micros=micros==0?elapsed/1000:(micros*3+elapsed/1000)/4;
        }
    }

    @Override public void step(){ step(true); }

    // All projection and transport passes run on every step. Only the last
    // solve before a draw needs to extract a surface from the particle field.
    void step(boolean publish){
        save();
        try {
            poll();
            boolean query=(tick%5==0 || active==0) && ready[write]==0;
            if (query) glQueryCounter(timestamps[2*write],GL_TIMESTAMP);
            bind();
            if(terrain!=null){
                glBindBuffer(GL_SHADER_STORAGE_BUFFER,buffers[8]);
                glBufferSubData(GL_SHADER_STORAGE_BUFFER,0L,terrain);
                terrain=null;
            }
            if(tick!=0) { reset.use(); reset.indirect(ALL_NODES); }
            start.use();
            glUniform1i(start.loc("spawn"),spawn);
            glDispatchCompute(1,1,1);
            glMemoryBarrier(BARRIER);
            move.use();
            glUniform1i(move.loc("mode"),mode);
            glUniform3iv(move.loc("seedSize"),seedSize);
            glUniform3fv(move.loc("seedPosition"),seed);
            glUniform1f(move.loc("flux"),flux);
            glUniform1ui(move.loc("tick"),tick);
            glUniform1f(move.loc("dt"),dt);
            glUniform4fv(move.loc("blast"),blast);
            glUniform1f(move.loc("reach"),reach);
            glUniform4fv(move.loc("drain"),drain);
            glUniform3fv(move.loc("body"),body);
            glUniform3fv(move.loc("bodyRadius"),size);
            glUniform3fv(move.loc("bodyVelocity"),motion);
            move.indirect(12);
            prefix.use();
            glDispatchCompute(W*H*L*8/128,1,1);
            glMemoryBarrier(GL_SHADER_STORAGE_BARRIER_BIT);
            sort.use(); sort.indirect(PARTICLES);
            // The old source is now the spatially sorted current frame.
            glBindBufferBase(GL_SHADER_STORAGE_BUFFER,0,buffers[1]);
            glBindBufferBase(GL_SHADER_STORAGE_BUFFER,1,buffers[0]);
            expand.use(); expand.indirect(FLUID);
            scatter.use(); scatter.indirect(PARTICLES);
            normalize.use(); normalize.indirect(ALL_NODES);
            divergence.use();
            glUniform1f(divergence.loc("dt"),dt);
            divergence.indirect(FLUID);
            pressure.use();
            int parity=pressure.loc("parity");
            for(int n=0;n<iterations;n++){
                glUniform1f(parity,1);
                pressure.indirect(FLUID);
                glUniform1f(parity,-1);
                pressure.indirect(FLUID);
            }
            project.use();
            glUniform1f(project.loc("flipRatio"),flip);
            project.indirect(ALL_NODES);
            // The pressure stencil is dead. Reuse its memory for the
            // projected velocity at the centres of occupied cells.
            centers.use(); centers.indirect(FLUID);
            trajectory.use();
            glUniform1f(trajectory.loc("dt"),dt);
            trajectory.indirect(FLUID);
            gather.use();
            glUniform1f(gather.loc("dt"),dt);
            glUniform1f(gather.loc("flipRatio"),flip);
            gather.indirect(PARTICLES);
            // Advance waves even on an intermediate, non-rendered FLIP step.
            int waveOffset=(tick&1)*W*H*L*16;
            wave.use();
            glUniform1f(wave.loc("dt"),dt);
            glUniform1i(wave.loc("waveOffset"),waveOffset);
            glDispatchCompute(W*H*L*16/128,1,1);
            glMemoryBarrier(BARRIER);
            surfaceElapsed+=dt;
            if(publish) {
                shell.use(); shell.indirect(FLUID);
                film.use();
                glUniform1f(film.loc("dt"),surfaceElapsed);
                glDispatchCompute(W*H*L*16/128,1,1);
                glMemoryBarrier(BARRIER);
                volume.use(); volume.indirect(PARTICLES);
                curtain.use(); curtain.indirect(FLUID);
                glBindBufferBase(GL_SHADER_STORAGE_BUFFER,0,history);
                level.use(); level.indirect(ALL_NODES);
                net.use();
                glUniform1i(net.loc("waveOffset"),waveOffset);
                glUniform1f(net.loc("dt"),surfaceElapsed);
                glUniform1f(net.loc("flowTime"),(float)((tick* (double)dt)%256.));
                net.indirect(ALL_NODES);
                surfaceElapsed=0;
                relax.use();
                for(int i=0;i<4;i++) {
                    glUniform1i(relax.loc("pass"),i);
                    relax.indirect(30);
                }
            }
            glMemoryBarrier(GL_TEXTURE_FETCH_BARRIER_BIT | GL_BUFFER_UPDATE_BARRIER_BIT);
            if(query) {
                glQueryCounter(timestamps[2*write+1],GL_TIMESTAMP);
                glBindBuffer(GL_COPY_WRITE_BUFFER,readback[write]);
                glCopyBufferSubData(GL_DISPATCH_INDIRECT_BUFFER,GL_COPY_WRITE_BUFFER,0,0,counts.length*4L);
                ready[write]=glFenceSync(GL_SYNC_GPU_COMMANDS_COMPLETE,0);
                write=(write+1)%ready.length;
            }
            if(spawn>0 && active==0) active=1;
            tick++;
            spawn=mode=0;
            blast[3]=drain[3]=size[0]=0;
            Arrays.fill(motion,0);
        } finally {restore();}
    }

    /** Blocking snapshot for isolated numerical regression tests. */
    float[] inspectWavePlane(int y) {
        int old=glGetInteger(GL_SHADER_STORAGE_BUFFER_BINDING);
        try {
            glMemoryBarrier(GL_BUFFER_UPDATE_BARRIER_BIT);
            glBindBuffer(GL_SHADER_STORAGE_BUFFER,buffers[8]);
            int plane=W*L*16;
            long start=(long)W*H*L*(1+2*8+3*16);
            float[] data=new float[plane*2];
            glGetBufferSubData(GL_SHADER_STORAGE_BUFFER,4*(start+2L*plane*(((tick-1)&1)*H+y)),data);
            return data;
        } finally {glBindBuffer(GL_SHADER_STORAGE_BUFFER,old);}
    }

    /** Blocking snapshot for isolated numerical regression tests. */
    public float[] inspect(){
        int old=glGetInteger(GL_SHADER_STORAGE_BUFFER_BINDING);
        try {
            glMemoryBarrier(GL_BUFFER_UPDATE_BARRIER_BIT);
            glBindBuffer(GL_SHADER_STORAGE_BUFFER,buffers[2]);
            glGetBufferSubData(GL_SHADER_STORAGE_BUFFER,0L,counts);
            active=counts[0]; lost=counts[7];
            if(active<0||active>capacity) throw new IllegalStateException("Corrupt particle count");
            float[] data=new float[active*12];
            glBindBuffer(GL_SHADER_STORAGE_BUFFER,buffers[0]);
            if(active>0) glGetBufferSubData(GL_SHADER_STORAGE_BUFFER,0L,data);
            return data;
        } finally { glBindBuffer(GL_SHADER_STORAGE_BUFFER,old); }
    }

    private static String resource(String name) {
        try (InputStream in=GpuFlip.class.getResourceAsStream("/assets/stillwater/shaders/compute/"+name)) {
            if(in==null) throw new IllegalStateException("Missing kernel "+name);
            return new String(in.readAllBytes(),StandardCharsets.UTF_8);
        } catch(IOException ex){throw new IllegalStateException(ex);}
    }

    private final class Kernel {
        final int id;
        final Map<String,Integer> locations=new HashMap<>();
        Kernel(String name) {
            int shader=glCreateShader(GL_COMPUTE_SHADER);
            id=glCreateProgram();
            try {
                String defines=switch(name) {
                    case "net" -> "#define MESH";
                    case "level" -> "#define HISTORY";
                    default -> "";
                };
                String base=resource("base.glsl").replace("#version 430 core","#version 430 core\n"+defines);
                glShaderSource(shader,base+"\n"+resource(name+".comp"));
                glCompileShader(shader);
                if(glGetShaderi(shader, GL_COMPILE_STATUS)==GL_FALSE)
                    throw new IllegalStateException(name+": "+glGetShaderInfoLog(shader));
                glAttachShader(id,shader);
                glLinkProgram(id);
                if(glGetProgrami(id,GL_LINK_STATUS)==GL_FALSE)
                    throw new IllegalStateException(name+": "+glGetProgramInfoLog(id));
                use();
                glUniform1i(loc("res"),res);
                glUniform1i(loc("capacity"),capacity);
                glUniform3iv(loc("dims"),dims);
                kernels.add(this);
            } catch(RuntimeException e) {
                glDeleteProgram(id);
                throw e;
            } finally { glDeleteShader(shader); }
        }
        void use(){ glUseProgram(id); }
        int loc(String key){return locations.computeIfAbsent(key,k->glGetUniformLocation(id,k));}
        void indirect(int offset) {
            glDispatchComputeIndirect(offset*4L);
            glMemoryBarrier(BARRIER);
        }
    }

    @Override public void close(){
        if(closed) return;
        for(long fence:ready) if(fence!=0) glDeleteSync(fence);
        glDeleteBuffers(buffers);
        if(history!=0) glDeleteBuffers(history);
        glDeleteBuffers(readback);
        glDeleteQueries(timestamps);
        for(Kernel k:kernels) glDeleteProgram(k.id);
        kernels.clear();
        closed=true;
    }
}
