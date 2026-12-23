package dev.stillwater;

import net.minecraft.client.render.VertexConsumer;
import net.minecraft.util.math.Vec3d;

/**
 * Vanilla translucent terrain ignores its signed-byte normals. Use a non-unit vector to
 * identify water and pack the current without changing the atlas UV, light or biome tint.
 * Each wrapper belongs to a single mesh build, so chunk workers share no mutable state.
 */
public final class WaterVertices implements VertexConsumer {
    private final VertexConsumer out;
    private final float flowX;
    private final float flowZ;
    private final int localY;
    private final int fallLength;
    private final boolean impact;
    private float height;

    public WaterVertices(VertexConsumer out, Vec3d velocity) {
        this.out = out;
        flowX = (95 + Math.round((float) velocity.x * 31)) / 127f;
        flowZ = (-95 + Math.round((float) velocity.z * 31)) / 127f;
        localY = 0;
        fallLength = -1;
        impact = false;
    }

    public WaterVertices(VertexConsumer out, int localY, int fallLength, boolean impact) {
        this.out = out;
        this.localY = localY;
        this.fallLength = fallLength;
        this.impact = impact;
        flowX = flowZ = 0;
    }

    @Override public VertexConsumer normal(float x, float y, float z) {
        if (fallLength < 0) {
            out.normal(1, flowX, flowZ);
        } else {
            // Carry the distance from the lip through chunk boundaries. Adjacent
            // blocks share the same time-of-flight at their common edge.
            float fromTop = Math.clamp(1 - height, 0f, 1f);
            float travel = (Math.round((fallLength + fromTop) * 4) - 127) / 127f;
            out.normal(-1, impact ? -1 + .4f * fromTop : -1, travel);
        }
        return this;
    }
    @Override public VertexConsumer vertex(float x, float y, float z) {
        height = y - localY;
        out.vertex(x, y, z);
        return this;
    }
    @Override public VertexConsumer color(int r, int g, int b, int a) { out.color(r, g, b, a); return this; }
    @Override public VertexConsumer texture(float u, float v) { out.texture(u, v); return this; }
    @Override public VertexConsumer overlay(int u, int v) { out.overlay(u, v); return this; }
    @Override public VertexConsumer light(int u, int v) { out.light(u, v); return this; }
}
