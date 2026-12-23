package dev.stillwater.physics;

import com.mojang.blaze3d.platform.GlStateManager;
import net.minecraft.client.gl.ShaderProgram;
import net.minecraft.client.world.ClientWorld;
import org.lwjgl.BufferUtils;
import org.lwjgl.opengl.GL30;

import java.nio.FloatBuffer;

/** Tick on the client thread and upload at most once per game tick, never per chunk. */
public final class WaterField {
    private static final int SIZE = LocalWater.SIZE;
    private static final int WIDTH = LocalWater.WIDTH;
    private static final FloatBuffer waves = BufferUtils.createFloatBuffer(SIZE * SIZE * 4);
    private static final FloatBuffer flow = BufferUtils.createFloatBuffer(WIDTH * WIDTH * 4);
    private static LocalWater sheet = new LocalWater();
    private static int lastUpload = -1;
    private static int heightTexture, currentTexture;

    private WaterField() {}

    public static void tick(ClientWorld world) {
        sheet.tick(world);
    }

    public static void reset() {
        sheet = new LocalWater();
        lastUpload = -1;
    }

    public static void release() {
        if (heightTexture != 0) GlStateManager._deleteTexture(heightTexture);
        if (currentTexture != 0) GlStateManager._deleteTexture(currentTexture);
        heightTexture = currentTexture = 0;
        reset();
    }

    private static int upload(int texture, int size, FloatBuffer buffer) {
        boolean create = texture == 0;
        if (create) texture = GlStateManager._genTexture();
        GlStateManager._bindTexture(texture);
        if (create) {
            GL30.glTexParameteri(GL30.GL_TEXTURE_2D, GL30.GL_TEXTURE_MIN_FILTER, GL30.GL_LINEAR);
            GL30.glTexParameteri(GL30.GL_TEXTURE_2D, GL30.GL_TEXTURE_MAG_FILTER, GL30.GL_LINEAR);
            GL30.glTexParameteri(GL30.GL_TEXTURE_2D, GL30.GL_TEXTURE_WRAP_S, GL30.GL_CLAMP_TO_EDGE);
            GL30.glTexParameteri(GL30.GL_TEXTURE_2D, GL30.GL_TEXTURE_WRAP_T, GL30.GL_CLAMP_TO_EDGE);
            GL30.glTexImage2D(GL30.GL_TEXTURE_2D, 0, GL30.GL_RGBA16F, size, size, 0,
                    GL30.GL_RGBA, GL30.GL_FLOAT, buffer);
        } else {
            GL30.glTexSubImage2D(GL30.GL_TEXTURE_2D, 0, 0, 0, size, size, GL30.GL_RGBA, GL30.GL_FLOAT, buffer);
        }
        return texture;
    }

    public static void bind(ShaderProgram program, double x, double z, float partialTick) {
        if (heightTexture == 0 || (sheet.wet() && lastUpload != sheet.revision())) {
            waves.clear();
            flow.clear();
            sheet.write(waves, flow);
            int previous = GL30.glGetInteger(GL30.GL_TEXTURE_BINDING_2D);
            int row = GL30.glGetInteger(GL30.GL_UNPACK_ROW_LENGTH);
            try {
                GL30.glPixelStorei(GL30.GL_UNPACK_ROW_LENGTH, 0);
                heightTexture = upload(heightTexture, SIZE, waves.flip());
                currentTexture = upload(currentTexture, WIDTH, flow.flip());
                lastUpload = sheet.revision();
            } finally {
                GL30.glPixelStorei(GL30.GL_UNPACK_ROW_LENGTH, row);
                GlStateManager._bindTexture(previous);
            }
        }
        program.addSampler("RippleField", heightTexture);
        program.addSampler("FlowField", currentTexture);
        program.getUniformOrDefault("WindowData").set(sheet.offsetX(x), sheet.offsetZ(z),
                sheet.wet() ? (float)WIDTH : 0f, partialTick);
    }
}
