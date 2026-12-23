package dev.stillwater.liquid;

import org.lwjgl.opengl.GL;
import java.util.Arrays;
import java.util.Locale;
import java.util.HashMap;

import static org.lwjgl.glfw.GLFW.*;
import static org.lwjgl.opengl.GL43.*;

/** Launch explicitly on a machine with a compute-capable OpenGL context. */
public final class GpuFlipTest {
    private static final int FULL=0x07ffffff;
    private static final int[] terrain=new int[32*24*32];
    private static void expect(boolean b,String message){if(!b) throw new AssertionError(message);}
    private static int index(int x,int y,int z){return x+32*(y+24*z);}
    private static void floor(){
        Arrays.fill(terrain,0);
        for(int x=0;x<32;x++) for(int z=0;z<32;z++) terrain[index(x,0,z)]=FULL;
    }
    private static void tank(int x,int y,int z,int w,int h,int l){
        for(int i=0;i<w;i++) for(int j=0;j<h;j++) for(int k=0;k<l;k++)
            if(i==0||k==0||j==0||i==w-1||k==l-1) terrain[index(x+i,y+j,z+k)]=FULL;
    }
    private static void steps(GpuFlip s,int n){
        for(int i=0;i<n;i++) s.step();
        int err=glGetError();
        expect(err==GL_NO_ERROR,"GL error "+Integer.toHexString(err));
    }
    private static GpuFlip create(int r,int cap) {
        GpuFlip s=new GpuFlip(r,cap);
        s.terrain(terrain);
        return s;
    }
    /** Inspect geometry only in the test. Edges on a closed interface must
     * appear once in each direction, including on the underside of the pool. */
    private static double[] mesh(GpuFlip s,boolean topology) {
        return mesh(s,topology,Float.NaN,Float.NaN);
    }
    private static double[] mesh(GpuFlip s,boolean topology,float probeX,float probeZ) {
        return mesh(s,topology,probeX,probeZ,null);
    }
    private static double[] mesh(GpuFlip s,boolean topology,float probeX,float probeZ,boolean[] covered) {
        int old=glGetInteger(GL_COPY_READ_BUFFER_BINDING);
        try {
            glMemoryBarrier(GL_BUFFER_UPDATE_BARRIER_BIT);
            int[] state=new int[33];
            glBindBuffer(GL_COPY_READ_BUFFER,s.drawCommand());
            glGetBufferSubData(GL_COPY_READ_BUFFER,0L,state);
            expect(state[29]==0,"sparse mesh overflow "+state[29]);
            expect(state[24]>0 && state[24]%6==0 && state[28]>0,"empty surface");
            int[] quads=new int[4*(state[24]/6)];
            glBindBuffer(GL_COPY_READ_BUFFER,s.quadBuffer());
            glGetBufferSubData(GL_COPY_READ_BUFFER,0L,quads);
            float[] verts=new float[(state[5]+state[6]+1)*8];
            glBindBuffer(GL_COPY_READ_BUFFER,s.surfaceBuffer());
            glGetBufferSubData(GL_COPY_READ_BUFFER,0L,verts);
            if(covered!=null) for(int i=0;i<quads.length;i+=4){
                int a=8*quads[i], b=8*quads[i+1], c=8*quads[i+2], d=8*quads[i+3];
                raster(verts,a,b,c,covered);
                raster(verts,a,c,d,covered);
            }
            var edges=new HashMap<Long,Integer>();
            double sum=0,sq=0;
            double closest=Double.POSITIVE_INFINITY;
            int n=0;
            for(int i=0;i<quads.length;i++){
                int a=quads[i], b=quads[(i&~3)+((i+1)&3)];
                expect(a>0 && a<verts.length/8 && b!=a,"invalid surface index");
                int j=a*8;
                float x=verts[j],y=verts[j+1],z=verts[j+2];
                expect(Float.isFinite(x+y+z+verts[j+4]+verts[j+5]+verts[j+6]),"nonfinite vertex");
                if(y>1 && y<1.25f && Float.isFinite(probeX))
                    closest=Math.min(closest,Math.hypot(x-probeX,z-probeZ));
                if(x>13 && x<18 && z>10 && z<14 && y>1.4){
                    n++;
                    sum+=y; sq+=(double)y*y;
                }
                if(topology){
                    long edge=((long)Math.min(a,b)<<32)|Math.max(a,b);
                    edges.merge(edge,a<b?1:-1,Integer::sum);
                }
            }
            long leaks=edges.values().stream().filter(e->e!=0).count();
            if(topology) System.out.printf("Mesh R%d vertices=%d quads=%d unpaired edges=%d%n",
                    s.resolution(),state[28],quads.length/4,leaks);
            expect(leaks==0,"unpaired surface edges");
            int divisor=Math.max(n,1);
            return new double[]{sum/divisor, Math.sqrt(Math.max(0.,sq/divisor-sum/divisor*sum/divisor)),closest};
        } finally {glBindBuffer(GL_COPY_READ_BUFFER,old);}
    }
    private static float[] data(GpuFlip s,int count){
        float[] v=s.inspect();
        expect(s.size()+s.escaped()==count,"Conservation: "+s.size()+" plus "+s.escaped()+" vs "+count);
        for(int k=4;k<v.length;k+=12) {
            float x=v[k],y=v[k+1],z=v[k+2];
            expect(Float.isFinite(x+y+z+v[k+4]+v[k+5]+v[k+6]),"nonfinite entry");
            expect(y>=1,"particle below floor");
            expect(v[k+3]>=0 && v[k+3]<=1,"invalid foam fraction");
            int mask=terrain[index((int)x,(int)y,(int)z)];
            int bit=(int)(x*3)%3+3*((int)(y*3)%3)+9*((int)(z*3)%3);
            if((mask&(1<<bit))!=0) throw new AssertionError("Particle in obstacle at "+x+" "+y+" "+z);
        }
        return v;
    }
    private static void door(int res) {
        floor();
        tank(11,0,8,9,8,8);
        for(int y=1;y<=2;y++) terrain[index(15,y,15)]=511;
        int per=8*res*res*res;
        try(GpuFlip s=create(res,42*per+32)){
            int n=s.fill(12,1,9,7,1,6);
            expect(n==42*per,"density");
            steps(s,150);
            float[] a=data(s,n);
            double mean=0,rms=0;
            for(int i=4;i<a.length;i+=12){
                expect(a[i+2]<15,"closed door leaked");
                expect(a[i+3]<.02f,"persistent foam in still water");
                mean+=a[i+1]-1;
                rms+=a[i+4]*a[i+4]+a[i+5]*a[i+5]+a[i+6]*a[i+6];
            }
            expect(s.escaped()==0,"closed tank lost particles");
            double[] top=mesh(s,true);
            double lo=top[0],hi=lo, deviation=top[1];
            for(int sample=0;sample<15;sample++){
                steps(s,2);
                double[] measurement=mesh(s,false);
                lo=Math.min(lo,measurement[0]);
                hi=Math.max(hi,measurement[0]);
                deviation=Math.max(deviation,measurement[1]);
            }
            System.out.printf(Locale.ROOT,"Surface height=[%.5f,%.5f] max spatial deviation=%.5f%n",lo,hi,deviation);
            expect(hi-lo<.02 && deviation<.05,"surface jitter");
            expect(mean/n>.46 && mean/n<.54 && Math.sqrt(rms/n)<.18,"unstable resting pool");
            System.out.printf(Locale.ROOT,"Rest R%d volume=%d meanHeight=%.3f speedRMS=%.3f%n",res,n,mean/n,Math.sqrt(rms/n));
            for(int y=1;y<=2;y++) terrain[index(15,y,15)]=0x1249249;
            s.terrain(terrain);
            steps(s,115);
            a=data(s,n);
            mesh(s,true);
            int out=0;
            for(int i=4;i<a.length;i+=12) if(a[i+2]>16) out++;
            System.out.println("Open door passed "+out+" of "+n);
            expect(out>per/4,"drain obstructed");
            float near=100;
            int inside=0;
            for(int i=4;i<a.length;i+=12){
                float dx=a[i]-13, dz=a[i+2]-10;
                near=Math.min(near,dx*dx+dz*dz);
                if(dx*dx+dz*dz<.14) inside++;
            }
            expect(s.scoop(13,4,10,0,-1,0,5),"ray missed tank near="+near+" samples="+inside);
            steps(s,3);
            s.inspect();
            expect(s.size()+s.escaped()<n,"did not scoop");
        }
    }
    // A translating water parcel must retain its centre of mass under
    // gravity. The grid trajectory correction must not create a sideways kick.
    private static void freeFall() {
        floor();
        try(GpuFlip s=create(9,16000)){
            int n=s.fill(12,8,12,1,1,1);
            for(int step=0;step<10;step++) {
                s.step(false);
                s.step(true);
            }
            float[] a=data(s,n);
            mesh(s,true);
            double x=0,y=0,z=0;
            for(int i=4;i<a.length;i+=12) {
                x+=a[i]; y+=a[i+1]; z+=a[i+2];
            }
            double target=8.5-24.*19.*20./(2.*60.*60.);
            double drift=Math.hypot(x/n-12.5,z/n-12.5);
            System.out.printf(Locale.ROOT,"Free fall y=%.5f reference=%.5f drift=%.6f%n",y/n,target,drift);
            expect(Math.abs(y/n-target)<.09 && drift<.015,"free-fall transport drift");
        }
    }

    private static void glass() {
        floor();
        tank(11,6,9,6,6,5);
        tank(10,1,13,8,4,8);
        try(GpuFlip s=create(8,150000)){
            int n=s.fill(12,7,10,4,2.5f,3);
            steps(s,75);
            float[] a=data(s,n);
            for(int i=4;i<a.length;i+=12) expect(a[i+1]>=7,"glass leak");
            for(int x=13;x<=14;x++) for(int y=7;y<=8;y++) terrain[index(x,y,13)]=0;
            s.terrain(terrain);
            int suspended=0, bottom=0, deflected=0;
            for(int t=0;t<16;t++){
                steps(s,9);
                a=data(s,n);
                int air=0;
                bottom=0;
                for(int i=4;i<a.length;i+=12){
                    float x=a[i],y=a[i+1],z=a[i+2];
                    if(y>5&&y<6.95&&z>14) air++;
                    double slip=Math.sqrt(a[i-4]*a[i-4]+a[i-3]*a[i-3]+a[i-2]*a[i-2]);
                    expect(slip*s.resolution()/60 <= .951,"unbounded transport correction");
                    if(slip>.1) deflected++;
                    if(y<5&&y>2&&x>11&&x<17&&z>14&&z<20) bottom++;
                }
                suspended=Math.max(suspended,air);
            }
            System.out.println("Glass stream peak "+suspended+", received "+bottom+" / "+n);
            mesh(s,true);
            expect(suspended>400 && bottom>.2*n,"glass did not transfer");
            expect(deflected>n/16,"inactive trajectory pass");
        }
    }

    private static void well(boolean roof) {
        floor();
        tank(14,0,14,4,4,4);
        if(roof) for(int x=14;x<18;x++) for(int z=14;z<18;z++) terrain[index(x,7,z)]=FULL;
        try(GpuFlip s=create(9,80000)) {
            int n=s.fill(15,1,15,2,2.75f,2);
            steps(s,36);
            s.burst(16,2,16,22,5.5f);
            float top=0;
            int outside=0, peak=0, peakFoam=0;
            for(int t=0;t<25;t++){
                steps(s,5);
                float[] v=data(s,n);
                int out=0, high=0, white=0;
                for(int i=4;i<v.length;i+=12) {
                    float dx=v[i]-16,dz=v[i+2]-16;
                    if(dx*dx+dz*dz>6.25) out++;
                    if(v[i+1]>8) high++;
                    if(v[i+3]>.18f) white++;
                    top=Math.max(top,v[i+1]);
                }
                peak=Math.max(peak,high);
                outside=Math.max(outside,out);
                peakFoam=Math.max(peakFoam,white);
            }
            System.out.printf(Locale.ROOT,"Well roof=%s top=%.2f high=%d/%d scattered=%d lost=%d%n",roof,top,peak,n,outside,s.escaped());
            mesh(s,true);
            expect(outside>n/20 && top>(roof?6.5f:8.5f),"well impulse");
            System.out.println("Well aerated peak "+peakFoam+" of "+n);
            expect(peakFoam>n/100,"no spray foam");
        }
    }

    // A sparse contact sheet should survive a small sampling gap, but
    // should not conceal a dry patch after water has been removed.
    private static void shallowSheet() {
        floor();
        try(GpuFlip s=create(10,32000)){
            int n=s.fill(12,1,12,4,.05f,4);
            steps(s,10);
            data(s,n);
            s.drain(14,1.025f,14,.24f);
            steps(s,6);
            double wet=mesh(s,true,14,14)[2];
            s.drain(14,1.025f,14,1.25f);
            steps(s,16);
            double dry=mesh(s,true,14,14)[2];
            System.out.printf(Locale.ROOT,"Distance to top of thin sheet: wet=%.4f drained=%.4f%n",wet,dry);
            expect(wet<.15 && dry>.6 && Double.isFinite(dry),"film continuity or drainage");
        }
    }
    // Orthographic probe of the middle step. Rasterise actual triangles,
    // so an open gap can't pass just because there are particles nearby.
    private static void raster(float[] v,int a,int b,int c,boolean[] covered) {
        if(v[a+2]<17.98f || v[a+2]>19.96f || v[a+1]<1.8f || v[a+1]>3.2f) return;
        float x=v[a],y=v[a+1],ux=v[b]-x,uy=v[b+1]-y,vx=v[c]-x,vy=v[c+1]-y;
        float det=ux*vy-vx*uy;
        if(Math.abs(det)<1e-9) return;
        int lo=Math.max(0,(int)((Math.min(x,Math.min(v[b],v[c]))-14)*20));
        int hi=Math.min(79,(int)((Math.max(x,Math.max(v[b],v[c]))-14)*20));
        for(int i=lo;i<=hi;i++) for(int j=0;j<16;j++){
            float dx=14+(i+.5f)*.05f-x,dy=2.1f+(j+.5f)*.05f-y;
            float u=(dx*vy-dy*vx)/det,w=(dy*ux-dx*uy)/det;
            if(u>=0 && w>=0 && u+w<=1) covered[i+j*80]=true;
        }
    }
    private static void cascade() {
        floor();
        for(int z=0;z<20;z++) for(int x=0;x<32;x++){
            int h=z<16?3:z<18?2:1;
            if((z==10 && Math.abs(x-16)<=3) || (z>=10 && z<16 && Math.abs(x-16)==3)) h+=2;
            if(z>=16 && Math.abs(x-16)==6) h++;
            for(int y=1;y<=h;y++) terrain[index(x,y,z)]=FULL;
        }
        int sum=0, samples=0, rise=0, spray=0, passed=0;
        try(GpuFlip s=create(10,460000)){
            int emitted=0;
            for(int i=1;i<=240;i++){
                int target=Math.round(i*13.4f*8000/60);
                emitted+=s.jet(16.5f,5.28f,13.5f,target-emitted,13.4f);
                boolean capture=i>=105 && i%15==0;
                s.step(capture || i%2==0);
                if(!capture) continue;
                float[] drops=data(s,emitted);
                boolean[] covered=new boolean[80*16];
                mesh(s,i==240,0,0,covered);
                for(boolean hit:covered) if(hit) sum++;
                samples+=covered.length;
                int up=0,high=0,downstream=0;
                for(int p=4;p<drops.length;p+=12) {
                    float y=drops[p+1],z=drops[p+2],vy=drops[p+5];
                    if(z>=21 && y<2) downstream++;
                    if(z>20 && z<24 && y>1.10f && vy>1) up++;
                    if(z>20 && z<24 && y>1.23f && vy>2) high++;
                }
                rise=Math.max(rise,up);
                spray=Math.max(spray,high);
                passed=Math.max(passed,downstream);
            }
        }
        System.out.printf(Locale.ROOT,"Cascade coverage=%.3f%% rise=%d spray=%d downstream=%d%n",100.*sum/samples,rise,spray,passed);
        expect(sum>.980*samples,"falling sheet fragmented");
        expect(rise>1200 && spray>420,"no breaking crest below the last ledge");
        expect(passed>8000,"water failed to cross three ledges");
    }
    private static void impactWaves(){
        floor();
        tank(11,0,11,6,4,6);
        try(GpuFlip s=create(8,60000)){
            int n=s.fill(12,1,12,4,.25f,4);
            steps(s,45);
            n+=s.fill(13.5f,2.25f,13.5f,1,.8f,1);
            float peak=0,offAxis=0,late=0;
            for(int t=0;t<270;t++){
                s.step(t%2==1);
                if(t%6!=5) continue;
                float[] h=s.inspectWavePlane(1);
                for(int j=0;j<h.length;j+=2){
                    float height=Math.abs(h[j]);
                    peak=Math.max(peak,height);
                    int x=(j/2)%128,z=(j/2)/128;
                    if(Math.hypot(x-55.5,z-55.5)>5.4) offAxis=Math.max(offAxis,height);
                    if(t>248) late=Math.max(late,height);
                }
                if(t==47) for(float value:s.inspectWavePlane(2)) expect(value==0,"wave on the wrong floor");
            }
            data(s,n);
            System.out.printf(Locale.ROOT,"Impulse wave peak=%.6f outer=%.6f settled=%.6f%n",peak,offAxis,late);
            expect(peak>.0005 && offAxis>.00005 && peak<=.08 && late<.0003,"damped wave propagation");
        }
    }
    private static void inletAndCap() {
        floor();
        tank(10,0,11,10,5,10);
        try(GpuFlip s=create(8,64000)){
            for(int t=0;t<50;t++) { s.jet(15,3,15,1500,13.4f); s.step(); }
            data(s,64000);
            s.drain(16,3,16,64);
            steps(s,12);
            expect(s.inspect().length==0,"drain");
            s.fill(14,1,14,1,1,1);
            steps(s,50);
            expect(s.inspect().length==4096*12,"empty domain re-use");
        }
    }
    public static void main(String[] args) {
        expect(glfwInit(),"GLFW unavailable");
        glfwWindowHint(GLFW_VISIBLE,GLFW_FALSE);
        glfwWindowHint(GLFW_CONTEXT_VERSION_MAJOR,4);
        glfwWindowHint(GLFW_CONTEXT_VERSION_MINOR,3);
        glfwWindowHint(GLFW_OPENGL_PROFILE,GLFW_OPENGL_CORE_PROFILE);
        long window=glfwCreateWindow(160,90,"Stillwater verification",0,0);
        expect(window!=0,"OpenGL 4.3 unavailable");
        try {
            glfwMakeContextCurrent(window);
            GL.createCapabilities();
            System.out.println(glGetString(GL_RENDERER)+" "+glGetString(GL_VERSION));
            expect(GpuFlip.supported(),"missing compute buffer slots");
            inletAndCap();
            shallowSheet();
            cascade();
            impactWaves();
            freeFall();
            door(6); door(10);
            if(args.length>0) door(Integer.parseInt(args[0]));
            glass();
            well(false); well(true);
            expect(glGetError()==GL_NO_ERROR,"GL cleanup error");
            System.out.println("GPU FLIP checks passed");
        } finally {
            glfwDestroyWindow(window);
            glfwTerminate();
        }
    }
}
