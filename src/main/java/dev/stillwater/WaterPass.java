package dev.stillwater;

import dev.stillwater.physics.WaterField;
import dev.stillwater.liquid.LiquidController;
import dev.stillwater.liquid.ParticleRenderer;
import com.mojang.blaze3d.platform.GlStateManager;
import com.mojang.blaze3d.systems.RenderSystem;
import net.minecraft.block.enums.CameraSubmersionType;
import net.minecraft.client.MinecraftClient;
import net.minecraft.client.gl.Framebuffer;
import net.minecraft.client.gl.ShaderProgram;
import net.minecraft.client.gl.SimpleFramebuffer;
import net.minecraft.client.render.BufferRenderer;
import net.minecraft.client.render.Tessellator;
import net.minecraft.client.render.VertexFormat;
import net.minecraft.client.render.VertexFormats;
import net.minecraft.util.math.BlockPos;
import net.minecraft.util.math.Vec3d;
import net.minecraft.world.LightType;
import org.joml.Matrix4f;
import org.lwjgl.opengl.GL30;

/** All state here is used on the render thread. Minecraft owns the shader lifetime. */
public final class WaterPass {
    private static ShaderProgram program;
    private static ShaderProgram underwaterProgram;
    private static Framebuffer scene;
    private static final Matrix4f worldToClip = new Matrix4f();
    private static final Matrix4f clipToWorld = new Matrix4f();
    private static final ParticleRenderer particles = new ParticleRenderer();

    private WaterPass() {}

    static void setProgram(ShaderProgram loaded) {
        program = loaded;
    }

    static void setUnderwaterProgram(ShaderProgram loaded) {
        underwaterProgram = loaded;
    }

    static void release() {
        particles.close();
        WaterField.release();
        releaseTarget();
    }

    private static void releaseTarget() {
        if (scene != null) {
            scene.delete();
            scene = null;
        }
    }

    private static void snapshot(Framebuffer main) {
        int w = main.textureWidth;
        int h = main.textureHeight;
        // Fabulous draws into a second framebuffer. Restore the exact original bindings
        // even if allocation changed both of them, and always sample the opaque main scene.
        int read = GL30.glGetInteger(GL30.GL_READ_FRAMEBUFFER_BINDING);
        int draw = GL30.glGetInteger(GL30.GL_DRAW_FRAMEBUFFER_BINDING);
        try {
            if (scene == null || scene.textureWidth != w || scene.textureHeight != h) {
                releaseTarget();
                scene = new SimpleFramebuffer(w, h, true, MinecraftClient.IS_SYSTEM_MAC);
                scene.setTexFilter(GL30.GL_LINEAR);
            }
            GlStateManager._glBindFramebuffer(GL30.GL_READ_FRAMEBUFFER, main.fbo);
            GlStateManager._glBindFramebuffer(GL30.GL_DRAW_FRAMEBUFFER, scene.fbo);
            GlStateManager._glBlitFrameBuffer(0, 0, w, h, 0, 0, w, h,
                    GL30.GL_COLOR_BUFFER_BIT | GL30.GL_DEPTH_BUFFER_BIT, GL30.GL_NEAREST);
        } finally {
            GlStateManager._glBindFramebuffer(GL30.GL_READ_FRAMEBUFFER, read);
            GlStateManager._glBindFramebuffer(GL30.GL_DRAW_FRAMEBUFFER, draw);
        }
    }

    // Draw just the opaque underwater scene. Water, glass, particles, hand and HUD
    // are still to be drawn. Keep the original depth buffer for those passes.
    private static void shadeLakebed(Framebuffer main, float x, float z, float time, float sunX, float sunlight) {
        if (underwaterProgram == null) return;
        int target = GL30.glGetInteger(GL30.GL_DRAW_FRAMEBUFFER_BINDING);
        boolean depthWrite = GL30.glGetBoolean(GL30.GL_DEPTH_WRITEMASK);
        try {
            GlStateManager._glBindFramebuffer(GL30.GL_DRAW_FRAMEBUFFER, main.fbo);
            RenderSystem.depthMask(false);
            underwaterProgram.addSampler("SceneColor", scene.getColorAttachment());
            underwaterProgram.addSampler("SceneDepth", scene.getDepthAttachment());
            underwaterProgram.getUniformOrDefault("ClipToWorld").set(clipToWorld);
            underwaterProgram.getUniformOrDefault("Eye").set(x, z, time);
            underwaterProgram.getUniformOrDefault("Daylight").set(sunX, sunlight);
            underwaterProgram.bind();
            var vertices = Tessellator.getInstance().begin(VertexFormat.DrawMode.TRIANGLES, VertexFormats.POSITION);
            vertices.vertex(-1, -1, -1);
            vertices.vertex(3, -1, -1);
            vertices.vertex(-1, 3, -1);
            BufferRenderer.draw(vertices.end());
        } finally {
            underwaterProgram.unbind();
            RenderSystem.depthMask(depthWrite);
            GlStateManager._glBindFramebuffer(GL30.GL_DRAW_FRAMEBUFFER, target);
        }
    }

    public static ShaderProgram prepare(ShaderProgram original, double x, double y, double z,
                                        Matrix4f modelView, Matrix4f projection) {
        if (program == null || Stillwater.mode == Stillwater.Mode.VANILLA) return original;
        var client = MinecraftClient.getInstance();
        var world = client.world;
        var main = client.getFramebuffer();
        if (world == null || !main.useDepthAttachment || main.textureWidth < 1 || main.textureHeight < 1) return original;

        snapshot(main);
        program.addSampler("SceneColor", scene.getColorAttachment());
        program.addSampler("SceneDepth", scene.getDepthAttachment());
        projection.mul(modelView, worldToClip);
        worldToClip.invert(clipToWorld);
        program.getUniformOrDefault("WorldToClip").set(worldToClip);
        program.getUniformOrDefault("ClipToWorld").set(clipToWorld);

        float tick = client.getRenderTickCounter().getTickDelta(false);
        float angle = world.getSkyAngleRadians(tick);
        boolean underwater = client.gameRenderer.getCamera().getSubmersionType() == CameraSubmersionType.WATER;
        Vec3d sky = world.getSkyColor(new Vec3d(x, y, z), tick);
        var liquid = LiquidController.frame(client);
        if (liquid != null && liquid.size() > 0) {
            particles.draw(liquid, scene, x, y, z, modelView, projection, sky, angle,
                    world.getSkyBrightness(tick), world.getRainGradient(tick));
            // Include particle water above or behind a regular lake in its refraction pass.
            snapshot(main);
        }
        program.getUniformOrDefault("SkyColor").set((float)sky.x, (float)sky.y, (float)sky.z);
        program.getUniformOrDefault("SunDir").set((float)-Math.sin(angle), (float)Math.cos(angle), 0f);
        program.getUniformOrDefault("Weather").set(world.getRainGradient(tick),
                world.getDimension().hasSkyLight() ? 1f : 0f, underwater ? 1f : 0f);
        // Bounded coordinates keep sub-block ripples stable at the world border. All
        // wave phases use integer harmonics of a 256-block tile and a 256-second cycle.
        float seconds = (Math.floorMod(world.getTime(), 5120L) + tick) / 20f;
        float tileX = (float)(x % 256.0);
        float tileZ = (float)(z % 256.0);
        program.getUniformOrDefault("Waves").set(tileX, tileZ, seconds, Stillwater.mode.waves);
        program.getUniformOrDefault("CameraY").set((float)y);
        WaterField.bind(program, x, z, tick);
        if (underwater) {
            float daylight = world.getLightLevel(LightType.SKY, BlockPos.ofFloored(x, y, z)) / 15f;
            daylight *= world.getSkyBrightness(tick) * (1f - .55f * world.getRainGradient(tick));
            shadeLakebed(main, tileX, tileZ, seconds, (float)-Math.sin(angle), daylight);
        }
        return program;
    }
}
