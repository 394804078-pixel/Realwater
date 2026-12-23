package dev.stillwater.liquid;

import net.minecraft.client.MinecraftClient;
import net.minecraft.client.gl.Framebuffer;
import net.minecraft.client.texture.SpriteAtlasTexture;
import net.minecraft.util.math.Vec3d;
import org.joml.Matrix4f;
import org.lwjgl.system.MemoryStack;

import java.io.IOException;
import java.io.InputStream;
import java.nio.charset.StandardCharsets;
import java.util.HashMap;
import java.util.Map;

import static org.lwjgl.opengl.GL31.*;
import static org.lwjgl.opengl.GL40.GL_DRAW_INDIRECT_BUFFER;
import static org.lwjgl.opengl.GL40.GL_DRAW_INDIRECT_BUFFER_BINDING;
import static org.lwjgl.opengl.GL40.glDrawArraysIndirect;

/** Rasterize one connected surface. No particle billboards are drawn. */
public final class ParticleRenderer implements AutoCloseable {
    private static final float[] ZERO = {0,0,0,0};
    private final float[] matrix = new float[16];
    private final Target depth = new Target();
    private final Target exit = new Target();
    private final State saved = new State();
    private int width, height, vao, positions, quads, cpuVertices, cpuQuads;
    private int blockView, blockStorage, revision = -1;
    private Program path, back, shade;
    private java.lang.ref.WeakReference<ParticleVolume> source;
    private int cpuCount;

    public void draw(ParticleVolume particles, Framebuffer scene, double cx, double cy, double cz,
                     Matrix4f view, Matrix4f projection, Vec3d sky, float angle, float daylight, float rain) {
        if (particles == null || particles.size() == 0) { source=null; return; }
        GpuFlip gpu=particles.gpu();
        int oldIndirect = gpu == null ? 0 : glGetInteger(GL_DRAW_INDIRECT_BUFFER_BINDING);
        saved.capture();
        try {
            glActiveTexture(GL_TEXTURE0);
            if(path==null) init();
            if (source==null || particles!=source.get()) {
                source=new java.lang.ref.WeakReference<>(particles);
                particles.invalidateUpload();
                revision = -1;
            }
            glBindVertexArray(vao);
            glDisable(GL_CULL_FACE);
            glDisable(GL_SCISSOR_TEST);
            glDisable(GL_DEPTH_TEST);
            glDepthMask(false);
            glColorMask(true,true,true,true);
            int w=scene.textureWidth, h=scene.textureHeight;
            int tw=Math.min(w,LiquidSettings.surfaceWidth());
            int th=Math.max(1,Math.round((float)h*tw/w));
            if(tw!=width || th!=height) {
                width=tw; height=th;
                depth.resize(width,height,GL_RG32F,GL_RG,false);
                exit.resize(width,height,GL_RGBA16F,GL_RGBA,true);
            }
            if(gpu!=null) glBindBuffer(GL_DRAW_INDIRECT_BUFFER,gpu.drawCommand());
            else {
                cpuCount=particles.uploadMesh(cpuVertices,cpuQuads,cpuCount);
                if(cpuCount==0) return;
            }
            glActiveTexture(GL_TEXTURE0);
            glBindTexture(GL_TEXTURE_BUFFER,positions);
            glTexBuffer(GL_TEXTURE_BUFFER,GL_RGBA32F,gpu==null?cpuVertices:gpu.surfaceBuffer());
            glActiveTexture(GL_TEXTURE1);
            glBindTexture(GL_TEXTURE_BUFFER,quads);
            glTexBuffer(GL_TEXTURE_BUFFER,GL_RGBA32UI,gpu==null?cpuQuads:gpu.quadBuffer());
            var field = particles.optics();
            glActiveTexture(GL_TEXTURE6);
            glBindTexture(GL_TEXTURE_BUFFER,blockView);
            if (revision != field.revision) {
                glBindBuffer(GL_TEXTURE_BUFFER, blockStorage);
                glBufferData(GL_TEXTURE_BUFFER, field.data, GL_DYNAMIC_DRAW);
                glTexBuffer(GL_TEXTURE_BUFFER, GL_RGBA32UI, blockStorage);
                revision = field.revision;
            }

            glViewport(0,0,width,height);
            glEnable(GL_BLEND);
            glBlendFunc(GL_ONE,GL_ONE);
            glBlendEquation(GL_FUNC_ADD);
            depth.write();
            glClearBufferfv(GL_COLOR,0,ZERO);
            setGeometry(path,particles,view,projection,cx,cy,cz);
            path.tex("OpaqueDepth",2,scene.getDepthAttachment());
            path.vec2("Pixel",1f/width,1f/height);
            drawSurface(gpu);

            glDisable(GL_BLEND);
            glDepthMask(true);
            glEnable(GL_DEPTH_TEST);
            glDepthFunc(GL_LEQUAL);
            // The first back-facing boundary is the far side of a jet or
            // droplet. Keep its *own* normal for the second Snell interface.
            exit.write();
            glClearBufferfv(GL_COLOR,0,ZERO);
            glClearBufferfv(GL_DEPTH,0,ONE);
            glEnable(GL_CULL_FACE);
            glCullFace(GL_FRONT);
            setGeometry(back,particles,view,projection,cx,cy,cz);
            drawSurface(gpu);
            glDisable(GL_CULL_FACE);
            glBindFramebuffer(GL_DRAW_FRAMEBUFFER,saved.draw);
            glViewport(0,0,w,h);
            setGeometry(shade,particles,view,projection,cx,cy,cz);
            shade.tex("OpaqueDepth",2,scene.getDepthAttachment());
            shade.tex("OpaqueColor",3,scene.getColorAttachment());
            shade.tex("Thickness",4,depth.texture);
            shade.tex("ExitSurface",5,exit.texture);
            shade.integer("Terrain",6);
            shade.tex("Atlas",7,MinecraftClient.getInstance().getBakedModelManager()
                    .getAtlas(SpriteAtlasTexture.BLOCK_ATLAS_TEXTURE).getGlId());
            shade.vec2("Pixel",1f/w,1f/h);
            shade.vec3("Sky",(float)sky.x,(float)sky.y,(float)sky.z);
            shade.vec3("Sun",(float)-Math.sin(angle),(float)Math.cos(angle),0);
            shade.vec2("Light",daylight,rain);
            shade.scalar("Radius",.474f/particles.resolution());
            drawSurface(gpu);
        } finally {
            if (gpu!=null) glBindBuffer(GL_DRAW_INDIRECT_BUFFER,oldIndirect);
            if(positions!=0) {
                glActiveTexture(GL_TEXTURE0);
                glBindTexture(GL_TEXTURE_BUFFER,positions);
                glTexBuffer(GL_TEXTURE_BUFFER,GL_RGBA32F,0);
                glActiveTexture(GL_TEXTURE1);
                glBindTexture(GL_TEXTURE_BUFFER,quads);
                glTexBuffer(GL_TEXTURE_BUFFER,GL_RGBA32UI,0);
            }
            saved.restore();
        }
    }

    private void setGeometry(Program shader,ParticleVolume volume,Matrix4f view,Matrix4f projection,
                             double x,double y,double z) {
        glUseProgram(shader.id);
        shader.integer("Vertices",0);
        shader.integer("Quads",1);
        shader.matrix("View",view,matrix);
        shader.matrix("Proj",projection,matrix);
        shader.vec3("Origin",(float)(volume.origin.getX()-x),(float)(volume.origin.getY()-y),
                (float)(volume.origin.getZ()-z));
        shader.scalar("Delay",(1-volume.alpha())*(volume.gpu()==null ? FlipSolver.STEP : 1f/60f));
    }

    private void drawSurface(GpuFlip gpu) {
        if(gpu!=null) glDrawArraysIndirect(GL_TRIANGLES,96L);
        else glDrawArrays(GL_TRIANGLES,0,cpuCount);
    }

    private void init() {
        vao=glGenVertexArrays();
        positions=glGenTextures();
        quads=glGenTextures();
        cpuVertices=glGenBuffers();
        cpuQuads=glGenBuffers();
        blockView=glGenTextures();
        blockStorage=glGenBuffers();
        path=new Program("surface","path");
        back=new Program("surface","back");
        shade=new Program("surface","liquid");
    }

    @Override public void close() {
        depth.close();
        exit.close();
        if(back!=null) back.close();
        if(blockView!=0) glDeleteTextures(blockView);
        if(blockStorage!=0) glDeleteBuffers(blockStorage);
        if(path!=null) path.close();
        if(shade!=null) shade.close();
        if(positions!=0) glDeleteTextures(positions);
        if(quads!=0) glDeleteTextures(quads);
        if(cpuVertices!=0) glDeleteBuffers(cpuVertices);
        if(cpuQuads!=0) glDeleteBuffers(cpuQuads);
        if(vao!=0) glDeleteVertexArrays(vao);
        positions=quads=cpuVertices=cpuQuads=vao=width=height=cpuCount=0;
        path=back=shade=null;
        blockView=blockStorage=0;
        revision=-1;
        source=null;
    }

    private static final float[] ONE={1,1,1,1};
    private static final class Target {
        private int fbo, texture, zBuffer;
        void write() { glBindFramebuffer(GL_DRAW_FRAMEBUFFER, fbo); }
        void resize(int w,int h,int format,int channels,boolean withDepth) {
            close();
            fbo = glGenFramebuffers();
            write();
            texture = glGenTextures();
            glBindTexture(GL_TEXTURE_2D,texture);
            glTexImage2D(GL_TEXTURE_2D,0,format,w,h,0,channels,GL_FLOAT,0L);
            glTexParameteri(GL_TEXTURE_2D,GL_TEXTURE_MIN_FILTER,GL_LINEAR);
            glTexParameteri(GL_TEXTURE_2D,GL_TEXTURE_MAG_FILTER,GL_LINEAR);
            glTexParameteri(GL_TEXTURE_2D,GL_TEXTURE_WRAP_S,GL_CLAMP_TO_EDGE);
            glTexParameteri(GL_TEXTURE_2D,GL_TEXTURE_WRAP_T,GL_CLAMP_TO_EDGE);
            glFramebufferTexture2D(GL_DRAW_FRAMEBUFFER,GL_COLOR_ATTACHMENT0,GL_TEXTURE_2D,texture,0);
            if(withDepth){
                zBuffer=glGenRenderbuffers();
                glBindRenderbuffer(GL_RENDERBUFFER,zBuffer);
                glRenderbufferStorage(GL_RENDERBUFFER,GL_DEPTH_COMPONENT24,w,h);
                glFramebufferRenderbuffer(GL_DRAW_FRAMEBUFFER,GL_DEPTH_ATTACHMENT,GL_RENDERBUFFER,zBuffer);
            }
            if (glCheckFramebufferStatus(GL_DRAW_FRAMEBUFFER) != GL_FRAMEBUFFER_COMPLETE)
                throw new IllegalStateException("Incomplete liquid target");
        }
        void close() {
            if (fbo != 0) glDeleteFramebuffers(fbo);
            if (texture != 0) glDeleteTextures(texture);
            if (zBuffer != 0) glDeleteRenderbuffers(zBuffer);
            fbo = texture = zBuffer = 0;
        }
    }

    private static final class Program {
        private final int id = glCreateProgram();
        private final Map<String,Integer> locations = new HashMap<>();
        Program(String vs, String fs) {
            try {
                attach(vs+".vsh",GL_VERTEX_SHADER);
                attach(fs+".fsh",GL_FRAGMENT_SHADER);
                glBindFragDataLocation(id,0,"result");

                glLinkProgram(id);
                if (glGetProgrami(id,GL_LINK_STATUS) == GL_FALSE)
                    throw new IllegalStateException(fs + " link: " + glGetProgramInfoLog(id));
            } catch (IOException | RuntimeException ex) {
                glDeleteProgram(id);
                throw new IllegalStateException("Could not load liquid shader " + fs, ex);
            }
        }
        void attach(String file,int type) throws IOException {
            String path = "/assets/stillwater/shaders/liquid/" + file;
            try (InputStream in = ParticleRenderer.class.getResourceAsStream(path)) {
                if (in == null) throw new IOException("Missing shader " + path);
                int s = glCreateShader(type);
                try {
                    glShaderSource(s, new String(in.readAllBytes(), StandardCharsets.UTF_8));
                    glCompileShader(s);
                    if (glGetShaderi(s, GL_COMPILE_STATUS) == GL_FALSE)
                        throw new IllegalStateException(file + ": " + glGetShaderInfoLog(s));
                    glAttachShader(id,s);
                } finally {
                    glDeleteShader(s);
                }
            }
        }
        int location(String key) { return locations.computeIfAbsent(key, k -> glGetUniformLocation(id,k)); }
        void integer(String key,int v) { glUniform1i(location(key),v); }
        void scalar(String key,float v) { glUniform1f(location(key),v); }
        void vec2(String key,float x,float y) { glUniform2f(location(key),x,y); }
        void vec3(String key,float x,float y,float z) { glUniform3f(location(key),x,y,z); }
        void matrix(String key,Matrix4f m,float[] data) { glUniformMatrix4fv(location(key),false,m.get(data)); }
        void tex(String name,int unit,int texture) {
            glActiveTexture(GL_TEXTURE0+unit);
            glBindTexture(GL_TEXTURE_2D,texture);
            integer(name,unit);
        }
        void close() { glDeleteProgram(id); }
    }

    /** Raw GL calls are isolated here. Restore all touched state before the
     * vanilla RenderSystem (which caches its own state) takes control again. */
    private static final class State {
        int draw, program, array, active, texBuffer, texQuads, buffer, func, src, dst, srcAlpha, dstAlpha, eq, eqAlpha;
        boolean depth, writeDepth, cull, blend, scissor;
        int blockView, cullMode, renderbuffer;
        final int[] textures = new int[8];
        final int[] viewport = new int[4];
        final boolean[] colors = new boolean[4];
        void capture() {
            draw=glGetInteger(GL_DRAW_FRAMEBUFFER_BINDING);
            program=glGetInteger(GL_CURRENT_PROGRAM);
            array=glGetInteger(GL_VERTEX_ARRAY_BINDING);
            glGetIntegerv(GL_VIEWPORT,viewport);
            active=glGetInteger(GL_ACTIVE_TEXTURE);
            for (int i=0;i<textures.length;i++) {
                glActiveTexture(GL_TEXTURE0+i);
                textures[i]=glGetInteger(GL_TEXTURE_BINDING_2D);
            }
            glActiveTexture(GL_TEXTURE0);
            texBuffer=glGetInteger(GL_TEXTURE_BINDING_BUFFER);
            glActiveTexture(GL_TEXTURE1);
            texQuads=glGetInteger(GL_TEXTURE_BINDING_BUFFER);
            glActiveTexture(GL_TEXTURE6);
            blockView=glGetInteger(GL_TEXTURE_BINDING_BUFFER);
            cullMode=glGetInteger(GL_CULL_FACE_MODE);
            renderbuffer=glGetInteger(GL_RENDERBUFFER_BINDING);
            buffer=glGetInteger(GL_TEXTURE_BUFFER);
            func=glGetInteger(GL_DEPTH_FUNC);
            src=glGetInteger(GL_BLEND_SRC_RGB);
            dst=glGetInteger(GL_BLEND_DST_RGB);
            srcAlpha=glGetInteger(GL_BLEND_SRC_ALPHA);
            dstAlpha=glGetInteger(GL_BLEND_DST_ALPHA);
            eq=glGetInteger(GL_BLEND_EQUATION_RGB);
            eqAlpha=glGetInteger(GL_BLEND_EQUATION_ALPHA);
            depth=glIsEnabled(GL_DEPTH_TEST);
            writeDepth=glGetBoolean(GL_DEPTH_WRITEMASK);
            try (var stack = MemoryStack.stackPush()) {
                var mask = stack.malloc(4);
                glGetBooleanv(GL_COLOR_WRITEMASK, mask);
                for (int i=0;i<4;i++) colors[i]=mask.get(i)!=0;
            }
            cull=glIsEnabled(GL_CULL_FACE);
            blend=glIsEnabled(GL_BLEND);
            scissor=glIsEnabled(GL_SCISSOR_TEST);
        }
        private void flag(int id,boolean b) { if (b) glEnable(id); else glDisable(id); }
        void restore() {
            glBindFramebuffer(GL_DRAW_FRAMEBUFFER,draw);
            glViewport(viewport[0],viewport[1],viewport[2],viewport[3]);
            glUseProgram(program);
            glBindVertexArray(array);
            glBindBuffer(GL_TEXTURE_BUFFER,buffer);
            glActiveTexture(GL_TEXTURE0);
            glBindTexture(GL_TEXTURE_BUFFER,texBuffer);
            glActiveTexture(GL_TEXTURE1);
            glBindTexture(GL_TEXTURE_BUFFER,texQuads);
            glActiveTexture(GL_TEXTURE6);
            glBindTexture(GL_TEXTURE_BUFFER,blockView);
            glBindRenderbuffer(GL_RENDERBUFFER,renderbuffer);
            glCullFace(cullMode);
            for (int i=0;i<textures.length;i++) {
                glActiveTexture(GL_TEXTURE0+i);
                glBindTexture(GL_TEXTURE_2D,textures[i]);
            }
            glActiveTexture(active);
            glDepthFunc(func);
            glDepthMask(writeDepth);
            glColorMask(colors[0],colors[1],colors[2],colors[3]);
            glBlendFuncSeparate(src,dst,srcAlpha,dstAlpha);
            glBlendEquationSeparate(eq,eqAlpha);
            flag(GL_DEPTH_TEST,depth);
            flag(GL_CULL_FACE,cull);
            flag(GL_BLEND,blend);
            flag(GL_SCISSOR_TEST,scissor);
        }
    }
}
