package dev.stillwater.liquid;

import net.minecraft.block.BlockState;
import net.minecraft.block.TransparentBlock;
import net.minecraft.client.MinecraftClient;
import net.minecraft.client.render.RenderLayer;
import net.minecraft.client.render.RenderLayers;
import net.minecraft.client.texture.Sprite;
import net.minecraft.client.texture.SpriteAtlasTexture;
import net.minecraft.client.world.ClientWorld;
import net.minecraft.util.math.BlockPos;
import net.minecraft.util.math.Direction;
import net.minecraft.util.math.random.Random;

import java.util.IdentityHashMap;
import java.util.Arrays;

/**
 * A compact view of the neighbouring terrain for rays that leave the camera.
 * One RGBA32UI texel per block, shared by reflection and transmission.
 * The two middle words locate a representative face in the live block atlas.
 * No block textures are copied, read back, or shipped with the mod.
 */
final class OpticalField {
    private static final int COUNT = CollisionField.W * CollisionField.H * CollisionField.L;
    private record Surface(int uv0, int uv1, int tint, int flags) {}
    private final BlockState[] seen = new BlockState[COUNT];
    private final IdentityHashMap<BlockState, Surface> materials = new IdentityHashMap<>();
    private final Random random = Random.create(42);
    private Sprite marker;
    final int[] data = new int[4 * COUNT];
    int revision;

    void begin() {
        // Resource reloads can move sprites even when the GL atlas name stays the same.
        Sprite active = MinecraftClient.getInstance().getBlockRenderManager().getModels()
                .getModelParticleSprite(net.minecraft.block.Blocks.STONE.getDefaultState());
        if (marker != active) {
            marker = active;
            materials.clear();
            Arrays.fill(seen, null);
            Arrays.fill(data, 0);
            revision++;
        }
    }

    private static int uv(float u, float v) {
        return Math.round(u * 65535f) | (Math.round(v * 65535f) << 16);
    }

    private Surface material(BlockState state) {
        var model = MinecraftClient.getInstance().getBlockRenderManager().getModel(state);
        var up = model.getQuads(state, Direction.UP, random);
        Sprite sprite = up.isEmpty() ? model.getParticleSprite() : up.getFirst().getSprite();
        int tint = up.isEmpty() ? -1 : up.getFirst().getColorIndex();
        int flags = 1;
        if (state.getBlock() instanceof TransparentBlock || RenderLayers.getBlockLayer(state) == RenderLayer.getTranslucent())
            flags |= 2;
        if (!sprite.getAtlasId().equals(SpriteAtlasTexture.BLOCK_ATLAS_TEXTURE)) flags = 0;
        return new Surface(uv(sprite.getMinU(),sprite.getMinV()), uv(sprite.getMaxU(),sprite.getMaxV()), tint, flags);
    }

    void put(int index, ClientWorld world, BlockPos pos, BlockState state, int shape) {
        int offset = index * 4;
        if (state == seen[index] && shape == data[offset+3]) return;
        seen[index] = state;
        revision++;
        data[offset+3] = shape;
        if (state == null || shape == 0) {
            data[offset] = 0;
            return;
        }
        Surface surface = materials.computeIfAbsent(state, this::material);
        int tint = surface.tint < 0 ? -1 : MinecraftClient.getInstance().getBlockColors()
                .getColor(state, world, pos, surface.tint);
        data[offset] = (surface.flags << 24) | (tint & 0xffffff);
        data[offset+1] = surface.uv0;
        data[offset+2] = surface.uv1;
    }
}
