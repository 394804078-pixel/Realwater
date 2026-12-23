package dev.stillwater.liquid;

import java.util.Arrays;

/** Sparse surface nets for the GL 3.2 fallback. Same format as the compute path. */
final class CpuSurface {
    static final class Mesh {
        float[] vertices=new float[8192];
        int[] indices=new int[4096];
        int count,quads;
    }
    private static final float ISO=1.38f;
    private static final int R=FlipSolver.RES;
    private final int y,z,size;
    private final float[] mass,history,u,v,w,film;
    private final FlipSolver solver;
    private final int[] active,candidates,vertex,offset;
    private final float[] f=new float[8];
    private int touched, cells;
    private float[] temp=new float[8192];

    CpuSurface(FlipSolver solver) {
        this.solver=solver;
        int width=solver.width,height=solver.height,length=solver.length;
        y=width*R+4;
        z=y*(height*R+4);
        size=z*(length*R+4);
        mass=new float[size]; history=new float[size];
        film=new float[size];
        u=new float[size]; v=new float[size]; w=new float[size];
        active=new int[size]; candidates=new int[size]; vertex=new int[size];
        offset=new int[]{0,1,y,y+1,z,z+1,z+y,z+y+1};
    }
    void build(float[] data,int count,Mesh m) {
        cells=touched=m.count=m.quads=0;
        for(int i=0;i<count*6;i+=6){
            float px=data[i+3]*R+2,py=data[i+4]*R+2,pz=data[i+5]*R+2;
            int k=(int)px+(int)py*y+(int)pz*z;
            px-=(int)px; py-=(int)py; pz-=(int)pz;
            float dx=(data[i+3]-data[i])/FlipSolver.STEP;
            float dy=(data[i+4]-data[i+1])/FlipSolver.STEP;
            float dz=(data[i+5]-data[i+2])/FlipSolver.STEP;
            for(int j=0;j<8;j++){
                float a=((j&1)==0?1-px:px)*((j&2)==0?1-py:py)*((j&4)==0?1-pz:pz);
                if(a<.000001f) continue;
                int q=k+offset[j];
                if(mass[q]==0) active[touched++]=q;
                mass[q]+=a;
                u[q]+=dx*a; v[q]+=dy*a; w[q]+=dz*a;
            }
        }
        // Filter only points on the same exposed supporting face. A single
        // wet point may not propagate recursively into dry parts of the map.
        int original=touched;
        for(int i=0;i<original;i++) {
            int k=active[i];
            if(!solver.hasBed(k)) {
                // Use the unfiltered samples on both sides of a falling
                // knot. Do this before writing history so iteration order
                // cannot propagate a sheet into empty space.
                if(solver.inAir(k) && v[k]<-mass[k] && mass[k]>.13f) {
                    float fall=Math.clamp((-v[k]/mass[k]-1)*.37f,0f,1f);
                    float around=.48f*(mass[k+y]+mass[k-y])+.24f*
                            (mass[k+1]+mass[k-1]+mass[k+z]+mass[k-z]);
                    film[k]=Math.max(film[k],(mass[k]+fall*Math.min(1.35f,around))/.31f);
                }
                continue;
            }
            float source=Math.min(1.5f,mass[k]);
            for(int dx=-1;dx<=1;dx++) for(int dz=-1;dz<=1;dz++){
                int other=k+dx+dz*z;
                if(!solver.hasBed(other)) continue;
                if(film[other]==0 && mass[other]==0) active[touched++]=other;
                film[other]+=source*(dx==0?2:1)*(dz==0?2:1);
            }
        }
        for(int i=0;i<touched;i++) {
            int k=active[i];
            float a=1/Math.max(.0001f,mass[k]);
            u[k]*=a; v[k]*=a; w[k]*=a;
            float rho=Math.max(mass[k],Math.min(3.15f,film[k]*.31f));
            film[k]=0;
            if(history[k]>0 && Math.abs(rho-history[k])<1.1f &&
                    u[k]*u[k]+v[k]*v[k]+w[k]*w[k]<1)
                rho=Math.abs(rho-history[k])<.085f ? history[k] : .22f*rho+.78f*history[k];
            mass[k]=history[k]=rho;
            if(rho<=ISO) continue;
            for(int d:offset) if(vertex[k-d]==0) { vertex[k-d]=-1; candidates[cells++]=k-d; }
        }
        for(int i=0;i<cells;i++) makeVertex(candidates[i],m);
        for(int i=0;i<cells;i++){
            int k=candidates[i];
            if(vertex[k]<1) continue;
            boolean inside=mass[k]>ISO;
            if(inside!=(mass[k+1]>ISO)) quad(m,k,y,z,inside);
            if(inside!=(mass[k+y]>ISO)) quad(m,k,z,1,inside);
            if(inside!=(mass[k+z]>ISO)) quad(m,k,1,y,inside);
        }
        smooth(m);
        for(int i=0;i<cells;i++) vertex[candidates[i]]=0;
        for(int i=0;i<touched;i++) {
            int k=active[i];
            mass[k]=u[k]=v[k]=w[k]=0;
        }
    }
    private void makeVertex(int k,Mesh m) {
        int mask=0;
        float sx=0,sy=0,sz=0,ax=0,ay=0,az=0,total=0;
        for(int j=0;j<8;j++){
            int a=k+offset[j];
            float density=mass[a];
            f[j]=density-ISO;
            if(f[j]>0) mask|=1<<j;
            sx+=((j&1)==0?density:-density);
            sy+=((j&2)==0?density:-density);
            sz+=((j&4)==0?density:-density);
            ax+=u[a]*density; ay+=v[a]*density; az+=w[a]*density; total+=density;
        }
        if(mask==0||mask==255) return;
        float px=0,py=0,pz=0,n=0;
        for(int j=0;j<8;j++) for(int t=0;t<3;t++){
            int a=j|(1<<t);
            if((f[j]>0)==(f[a]>0)) continue;
            float l=Math.clamp(f[j]/(f[j]-f[a]),.015f,.985f);
            px+=t==0?l:j&1; py+=t==1?l:(j>>1)&1; pz+=t==2?l:j>>2;
            n++;
        }
        int b=m.count++*8;
        vertex[k]=m.count;
        if(b+8>m.vertices.length) m.vertices=Arrays.copyOf(m.vertices,m.vertices.length*2);
        float[] d=m.vertices;
        d[b]=(k%y-2+px/n)/R;
        d[b+1]=(k%z/y-2+py/n)/R;
        d[b+2]=(k/z-2+pz/n)/R;
        float len=(float)Math.sqrt(sx*sx+sy*sy+sz*sz);
        if(len<1e-6f) {sy=1; len=1;}
        d[b+4]=sx/len; d[b+5]=sy/len; d[b+6]=sz/len;
        d[b+7]=(ax*sx+ay*sy+az*sz)/(len*total);
        d[b+3]=Math.clamp((Math.abs(d[b+7])-3)/15,0f,.8f);
    }
    private void quad(Mesh m,int k,int a,int b,boolean positive){
        int v0=vertex[k]-1,v1=vertex[k-a]-1,v2=vertex[k-a-b]-1,v3=vertex[k-b]-1;
        if((v0|v1|v2|v3)<0) return;
        int i=m.quads++*4;
        if(i+4>m.indices.length) m.indices=Arrays.copyOf(m.indices,m.indices.length*2);
        m.indices[i]=v0; m.indices[i+1]=positive?v1:v3;
        m.indices[i+2]=v2; m.indices[i+3]=positive?v3:v1;
    }
    private void smooth(Mesh m) {
        int length=m.count*8;
        if(temp.length<length) temp=new float[m.vertices.length];
        float[] d=m.vertices;
        for(int pass=0;pass<2;pass++){
            Arrays.fill(temp,0,length,0f);
            for(int q=0;q<m.quads*4;q+=4) for(int j=0;j<4;j++){
                int a=m.indices[q+j]*8,b=m.indices[q+((j+1)&3)]*8;
                float dot=d[a+4]*d[b+4]+d[a+5]*d[b+5]+d[a+6]*d[b+6];
                if(dot<-.4f) continue;
                for(int k=0;k<3;k++){
                    temp[a+k]+=d[b+k];
                    temp[a+4+k]+=d[b+4+k];
                }
                temp[a+3]++;
            }
            for(int i=0;i<length;i+=8){
                float n=temp[i+3];
                if(n<1) continue;
                for(int k=0;k<3;k++){
                    d[i+k]+=.36f*(temp[i+k]/n-d[i+k]);
                    d[i+4+k]+=temp[i+4+k]/n;
                }
                float len=(float)Math.sqrt(d[i+4]*d[i+4]+d[i+5]*d[i+5]+d[i+6]*d[i+6]);
                for(int k=4;k<7;k++) d[i+k]/=len;
            }
        }
    }
}
