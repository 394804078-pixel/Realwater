package dev.stillwater.physics;

import net.minecraft.client.MinecraftClient;
import net.minecraft.client.world.ClientWorld;
import net.minecraft.entity.Entity;
import net.minecraft.fluid.FlowableFluid;
import net.minecraft.fluid.FluidState;
import net.minecraft.fluid.Fluids;
import net.minecraft.util.math.BlockPos;
import net.minecraft.util.math.MathHelper;
import net.minecraft.util.math.Vec3d;

import java.nio.FloatBuffer;
import java.util.HashMap;
import java.util.Map;
import java.util.Random;

/** Terrain, moving boundaries and impulses for the visible sheet of water nearest the camera. */
public final class LocalWater {
    static final int WIDTH = 40;
    static final int SCALE = 4;
    static final int SIZE = WIDTH * SCALE;
    static final float DRY = -1000f;
    private final RippleGrid grid = new RippleGrid(SIZE);
    private final float[] surface = new float[WIDTH * WIDTH];
    private final float[] depth = new float[surface.length];
    private final float[] currentX = new float[surface.length];
    private final float[] currentZ = new float[surface.length];
    private final float[] impacts = new float[surface.length];
    private final float[] previous = new float[SIZE * SIZE];
    private final Map<Integer, Vec3d> lastPosition = new HashMap<>();
    private final BlockPos.Mutable cursor = new BlockPos.Mutable();
    private final Random rain = new Random(1203);
    private boolean initialized;
    private boolean wet;
    private int originX, originZ, eyeBlock, ticks;

    private static boolean water(FluidState state) {
        return state.isOf(Fluids.WATER) || state.isOf(Fluids.FLOWING_WATER);
    }

    private static boolean falling(FluidState state) {
        return state.isOf(Fluids.FLOWING_WATER) && state.get(FlowableFluid.FALLING);
    }

    public void tick(ClientWorld world) {
        var client = MinecraftClient.getInstance();
        if (client.player == null || client.isPaused() || world.getTickManager().isFrozen()) return;
        Vec3d eye = client.gameRenderer.getCamera().getPos();
        int x0 = MathHelper.floor(eye.x) - WIDTH / 2;
        int z0 = MathHelper.floor(eye.z) - WIDTH / 2;
        int y0 = MathHelper.floor(eye.y);
        boolean moved = !initialized || originX != x0 || originZ != z0 || eyeBlock != y0;
        if (moved) {
            if (initialized) {
                int dx = Math.clamp(x0 - originX, -WIDTH, WIDTH);
                int dz = Math.clamp(z0 - originZ, -WIDTH, WIDTH);
                grid.shift(dx * SCALE, dz * SCALE);
            }
            originX = x0;
            originZ = z0;
            eyeBlock = y0;
            initialized = true;
        }
        // A complete terrain refresh every 0.2 s also picks up bucket edits and newly loaded chunks.
        if (moved || (ticks & 3) == 0) refresh(world);
        ticks++;
        if (!wet) {
            lastPosition.clear();
            return;
        }
        for (int z = 0; z < SIZE; ++z)
            for (int x = 0; x < SIZE; ++x) previous[x + z * SIZE] = grid.height(x, z);
        driveWaterfalls();
        driveEntities(world);
        driveRain(world);
        grid.step();
    }

    private void refresh(ClientWorld world) {
        wet = false;
        for (int z = 0; z < WIDTH; z++) {
            for (int x = 0; x < WIDTH; x++) {
                int i = x + z * WIDTH;
                surface[i] = DRY;
                currentX[i] = currentZ[i] = impacts[i] = depth[i] = 0;
                int wx = originX + x, wz = originZ + z;
                if (world.isChunkLoaded(wx >> 4, wz >> 4)) sampleColumn(world, wx, wz, i);
            }
        }
        spreadImpactCurrent();
        // One dry solver cell separates disconnected pools at different elevations.
        for (int z = 0; z < SIZE; z++) {
            for (int x = 0; x < SIZE; x++) {
                int i = x / SCALE + (z / SCALE) * WIDTH;
                boolean cliff = (x > 0 && x % SCALE == 0 && disconnect(i, i - 1))
                        || (z > 0 && z % SCALE == 0 && disconnect(i, i - WIDTH));
                grid.setCell(x, z, cliff ? 0 : depth[i], currentX[i], currentZ[i]);
            }
        }
    }

    // Redirect a falling jet into the open sides of the pool. A short radial
    // outflow carries the aerated water away from the impact instead of pinning
    // the foam to the block below the fall. The solver rejects dry faces.
    private void spreadImpactCurrent() {
        for (int i = 0; i < impacts.length; i++) {
            float energy = impacts[i];
            if (energy <= 0 || depth[i] == 0) continue;
            int x = i % WIDTH, z = i / WIDTH;
            for (int dz = -2; dz <= 2; dz++) {
                for (int dx = -2; dx <= 2; dx++) {
                    int r2 = dx * dx + dz * dz;
                    if (r2 == 0 || r2 > 5 || x + dx < 0 || x + dx >= WIDTH || z + dz < 0 || z + dz >= WIDTH) continue;
                    int j = i + dx + dz * WIDTH;
                    if (depth[j] == 0 || disconnect(i, j)) continue;
                    int middle = i + Integer.signum(dx) + Integer.signum(dz) * WIDTH;
                    if (depth[middle] == 0 || disconnect(i, middle)) continue;
                    if (dx != 0 && dz != 0 && (depth[i + Integer.signum(dx)] == 0
                            || depth[i + Integer.signum(dz) * WIDTH] == 0)) continue;
                    float force = energy * 1.35f / (r2 * (float)Math.sqrt(r2));
                    currentX[j] = Math.clamp(currentX[j] + force * dx, -3f, 3f);
                    currentZ[j] = Math.clamp(currentZ[j] + force * dz, -3f, 3f);
                }
            }
        }
    }

    private boolean disconnect(int i, int j) {
        return depth[i] > 0 && depth[j] > 0 && Math.abs(surface[i] - surface[j]) > .85f;
    }

    private void sampleColumn(ClientWorld world, int x, int z, int i) {
        int y = Math.min(eyeBlock + 2, world.getTopY() - 1);
        int stop = Math.max(eyeBlock - 14, world.getBottomY());
        FluidState fluid;
        while (y >= stop && !water(world.getFluidState(cursor.set(x, y, z)))) y--;
        if (y < stop) return;
        fluid = world.getFluidState(cursor);
        // A falling column belongs to the receiving pool, not the source pool at its lip.
        if (falling(fluid)) {
            while (y > stop && falling(world.getFluidState(cursor.set(x, y - 1, z)))) y--;
            if (world.getFluidState(cursor.set(x, y - 1, z)).isOf(Fluids.WATER)) y--;
            fluid = world.getFluidState(cursor.set(x, y, z));
        } else {
            for (int k = 0; k < 16; ++k) {
                FluidState next = world.getFluidState(cursor.set(x, y + 1, z));
                if (!water(next) || falling(next)) break;
                y++;
                fluid = next;
            }
        }
        int drop = falling(fluid) ? 1 : 0;
        for (int k = 1; k <= 32 && falling(world.getFluidState(cursor.set(x, y + k, z))); ++k) drop++;
        if (drop > 0) impacts[i] = Math.min(1f, (float)Math.sqrt(drop / 7f));
        cursor.set(x, y, z);
        if (world.getBlockState(cursor).isSolidBlock(world, cursor)) return;
        float level = fluid.getHeight();
        surface[i] = y + level;
        wet = true;
        // Vanilla's vector points down the liquid level gradient. A stationary source next
        // to a lower flowing block can have a nonzero exit velocity too.
        Vec3d flow = fluid.getVelocity(world, cursor);
        float speed = fluid.isStill() ? 1.0f : 2.35f;
        currentX[i] = (float) flow.x * speed;
        currentZ[i] = (float) flow.z * speed;
        for (int k = 1; k <= 5 && water(world.getFluidState(cursor.set(x, y - k, z))); k++) level++;
        depth[i] = level;
    }

    private void driveWaterfalls() {
        for (int i = 0; i < impacts.length; i++) {
            float energy = impacts[i];
            if (energy <= 0 || depth[i] == 0) continue;
            int wx = (originX + i % WIDTH) & 255;
            int wz = (originZ + i / WIDTH) & 255;
            float a = ticks * 1.23f + wx * 1.75f + wz * 3.31f;
            float x = (i % WIDTH + .5f) * SCALE - .5f + .83f * (float)Math.sin(a);
            float z = (i / WIDTH + .5f) * SCALE - .5f + .88f * (float)Math.cos(.78f * a);
            grid.impulse(x, z, 4.6f, .039f * energy * (float)Math.sin(a * .73), .24f * energy);
        }
    }

    private void driveEntities(ClientWorld world) {
        for (Entity entity : world.getEntities()) {
            if (entity.isSpectator() || entity.isRemoved()) continue;
            Vec3d pos = entity.getPos();
            int x = MathHelper.floor(pos.x) - originX, z = MathHelper.floor(pos.z) - originZ;
            if (x < 0 || z < 0 || x >= WIDTH || z >= WIDTH) continue;
            float level = surface[x + z * WIDTH];
            if (level == DRY || pos.y > level + 4 || pos.y + entity.getHeight() < level - 1) continue;
            Vec3d last = lastPosition.put(entity.getId(), pos);
            if (last == null || last.squaredDistanceTo(pos) > 9.0) continue;
            double bottom = entity.getBoundingBox().minY;
            float vx = (float)(pos.x - last.x), vz = (float)(pos.z - last.z);
            float vy = (float)(pos.y - last.y);
            float gx = (float)(pos.x - originX) * SCALE - .5f;
            float gz = (float)(pos.z - originZ) * SCALE - .5f;
            float radius = Math.clamp(entity.getWidth() * SCALE * 1.5f, 1.75f, 6.5f);
            // Detect crossings geometrically. Network-interpolated entities often report a
            // zero velocity, and isTouchingWater may already be true on the preceding tick.
            if (bottom <= level && bottom - vy > level && vy < -.05f) {
                float force = Math.min(1f, -vy * 1.8f);
                grid.impulse(gx, gz, radius + 1.9f, -.155f * force, force * .54f);
            } else if (vy < -.08f && bottom < level && bottom + entity.getHeight() > level) {
                // Displace water while more of the body is entering, even if horizontal speed is zero.
                grid.impulse(gx, gz, radius + 1.5f, Math.max(-.060f, vy * .145f), .04f);
            } else if (vy > .05f && bottom > level && bottom - vy <= level) {
                grid.impulse(gx, gz, radius + 1, Math.min(.06f, vy * .18f), .18f);
            }
            if (bottom > level + .14 || bottom + entity.getHeight() < level) continue;
            float speed = (float)Math.sqrt(vx * vx + vz * vz);
            if (speed > .012f) {
                float push = Math.min(.044f, speed * .14f);
                float ox = vx / speed * radius * .55f, oz = vz / speed * radius * .55f;
                grid.impulse(gx + ox, gz + oz, radius, push, .0f);
                grid.impulse(gx - ox, gz - oz, radius, -push, push * 3.0f);
            }
        }
        if ((ticks & 63) == 0) lastPosition.keySet().removeIf(id -> world.getEntityById(id) == null);
    }

    private void driveRain(ClientWorld world) {
        float rainAmount = world.getRainGradient(1);
        if (rainAmount <= 0) return;
        for (int n = 0; n < 16 * rainAmount; n++) {
            int x = rain.nextInt(WIDTH), z = rain.nextInt(WIDTH);
            int i = x + z * WIDTH;
            if (depth[i] > 0 && world.hasRain(cursor.set(originX + x, MathHelper.ceil(surface[i]), originZ + z))) {
                grid.impulse((x + rain.nextFloat()) * SCALE - .5f, (z + rain.nextFloat()) * SCALE - .5f,
                        1.65f, -.012f, .015f);
            }
        }
    }

    float offsetX(double x) { return (float)(x - originX); }
    float offsetZ(double z) { return (float)(z - originZ); }
    int revision() { return ticks; }
    boolean wet() { return wet; }

    void write(FloatBuffer waves, FloatBuffer currents) {
        for (int z = 0; z < SIZE; z++) {
            for (int x = 0; x < SIZE; x++) {
                int cell = x / SCALE + (z / SCALE) * WIDTH;
                waves.put(previous[x + z * SIZE]).put(grid.height(x, z)).put(grid.foam(x, z)).put(surface[cell]);
            }
        }
        for (int i = 0; i < surface.length; i++) {
            currents.put(currentX[i]).put(currentZ[i]).put(impacts[i]).put(depth[i]);
        }
    }
}
