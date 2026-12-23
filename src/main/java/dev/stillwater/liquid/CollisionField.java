package dev.stillwater.liquid;

import net.minecraft.client.world.ClientWorld;
import net.minecraft.util.math.BlockPos;
import net.minecraft.util.shape.VoxelShape;
import net.minecraft.util.shape.VoxelShapes;

import java.util.IdentityHashMap;

/** Read live world data only on Minecraft's client thread. The worker only sees
 * immutable arrays of masks, including partially occupied cells such as doors. */
final class CollisionField {
    static final int W = 32, H = 24, L = 32;
    private final IdentityHashMap<VoxelShape, Integer> masks = new IdentityHashMap<>();
    private final BlockPos.Mutable cursor = new BlockPos.Mutable();
    private int[] current = new int[W*H*L];
    private int[] scratch = new int[W*H*L];
    private int packed;
    private boolean initialized;
    final OpticalField optics = new OpticalField();

    private void markBox(double x0, double y0, double z0, double x1, double y1, double z1) {
        final int r = FlipSolver.RES;
        // Prefer sample centres, but keep thin walls even if no centre is inside.
        int xMin = Math.clamp((int)Math.floor(x0*r + .5), 0, r-1);
        int yMin = Math.clamp((int)Math.floor(y0*r + .5), 0, r-1);
        int zMin = Math.clamp((int)Math.floor(z0*r + .5), 0, r-1);
        int xMax = Math.clamp((int)Math.ceil(x1*r - .5), xMin+1, r);
        int yMax = Math.clamp((int)Math.ceil(y1*r - .5), yMin+1, r);
        int zMax = Math.clamp((int)Math.ceil(z1*r - .5), zMin+1, r);
        for (int z=zMin; z<zMax; ++z)
            for (int y=yMin; y<yMax; ++y)
                for (int x=xMin; x<xMax; ++x)
                    packed |= 1 << (x+r*(y+r*z));
    }

    int mask(VoxelShape shape) {
        if (shape.isEmpty()) return 0;
        if (shape == VoxelShapes.fullCube()) return FlipSolver.FULL;
        Integer cached = masks.get(shape);
        if (cached != null) return cached;
        packed = 0;
        shape.forEachBox(this::markBox);
        if (masks.size() > 2048) masks.clear();
        masks.put(shape, packed);
        return packed;
    }

    /** Null means the previous immutable snapshot is still valid. */
    int[] read(ClientWorld world, BlockPos base) {
        optics.begin();
        boolean changed = !initialized;
        int i = 0;
        for (int z=0; z<L; z++) {
            int wz = base.getZ()+z;
            for (int y=0; y<H; y++) {
                int wy = base.getY()+y;
                for (int x=0; x<W; x++, i++) {
                    int wx = base.getX()+x, value;
                    if (wy < world.getBottomY() || !world.isChunkLoaded(wx >> 4, wz >> 4)) {
                        value = FlipSolver.FULL;
                        optics.put(i, world, cursor, null, 0);
                    } else {
                        var state = world.getBlockState(cursor.set(wx, wy, wz));
                        value = state.isAir() ? 0 : mask(state.getCollisionShape(world, cursor));
                        optics.put(i, world, cursor, value == 0 ? null : state, value);
                    }
                    scratch[i] = value;
                    if (current[i] != value) changed = true;
                }
            }
        }
        if (!changed) return null;
        initialized = true;
        current = scratch;
        scratch = new int[W*H*L];
        return current;
    }
}
