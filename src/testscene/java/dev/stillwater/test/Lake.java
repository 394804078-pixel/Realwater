package dev.stillwater.test;

import net.minecraft.block.Block;
import net.minecraft.block.Blocks;
import net.minecraft.fluid.Fluids;
import net.minecraft.server.world.ServerWorld;
import net.minecraft.util.math.BlockPos;

import java.util.Random;

/** Small, deterministic landscape in the disposable flat world. */
final class Lake {
    static final int WATER = -52;
    private final ServerWorld world;
    private final Random random = new Random(1024);
    private final BlockPos.Mutable cursor = new BlockPos.Mutable();

    Lake(ServerWorld world) {
        this.world = world;
    }

    void generate() {
        for (int x = -48; x <= 31; x++) {
            for (int z = -42; z <= 42; z++) {
                int y = elevation(x, z);
                for (int h = -60; h < y; h++) put(x, h, z, h == y - 1 ? Blocks.DIRT : Blocks.STONE);
                if (y <= WATER) {
                    boolean rocks = Math.sin(z * .74 + x * .35) + Math.cos(x * .47) > 1.1;
                    put(x, y, z, rocks ? (random.nextBoolean() ? Blocks.GRAVEL : Blocks.ANDESITE) : Blocks.SAND);
                    for (int h = y + 1; h <= WATER; h++) put(x, h, z, Blocks.WATER);
                    if (y <= WATER - 2 && random.nextDouble() < (rocks ? .20 : .014)) put(x, y + 1, z, Blocks.SEAGRASS);
                    if (y == WATER - 1 && random.nextInt(16) == 0) put(x, WATER + 1, z, Blocks.LILY_PAD);
                } else {
                    put(x, y, z, Blocks.GRASS_BLOCK);
                    int choice = random.nextInt(38);
                    if (choice < 11) put(x, y + 1, z, choice == 0 ? Blocks.OXEYE_DAISY :
                            choice == 1 ? Blocks.DANDELION : Blocks.SHORT_GRASS);
                }
            }
        }
        for (int x = -44; x < 28; x += 4) {
            for (int z = -39; z <= 39; z += 4) {
                int tx = x + random.nextInt(4), tz = z + random.nextInt(4);
                int y = elevation(tx, tz);
                if (y <= WATER || random.nextDouble() < .26 || (tx > 12 && Math.abs(tz) < 14)) continue;
                if (tz > -12 && tz < -2 && tx < 0) continue; // keep sunset visible
                tree(tx, y + 1, tz);
            }
        }
        for (int i = 0; i < 46; i++) {
            double a = i * 2.39996;
            int x = (int) (Math.sin(a) * 24) - 2;
            int z = (int) (Math.cos(a) * 19) - 1;
            if (elevation(x, z) < WATER - 1 || elevation(x, z) > WATER || Math.abs(z) < 7) continue;
            put(x, WATER + 1, z, random.nextBoolean() ? Blocks.MOSSY_COBBLESTONE : Blocks.ANDESITE);
            if (random.nextBoolean()) put(x + 1, WATER + 1, z, Blocks.STONE);
        }
        for (int x = 12; x <= 23; x++) {
            for (int z = 0; z <= 2; z++) put(x, WATER + 1, z, Blocks.SPRUCE_PLANKS);
            if (x % 4 == 0) {
                for (int z : new int[]{0, 2}) {
                    for (int y = WATER - 5; y <= WATER + 2; y++) put(x, y, z, Blocks.SPRUCE_LOG);
                    put(x, WATER + 3, z, Blocks.LANTERN);
                }
            }
        }
        world.setSpawnPos(new BlockPos(16, WATER + 2, 1), 90);
    }

    private int elevation(int x, int z) {
        double shore = Math.hypot((x + 2) / 25.0, (z + 1) / 20.0)
                + .044 * Math.sin(x * .50 + z * .32) + .051 * Math.sin(z * .45 - x * .16)
                + .028 * Math.cos(z * .56 + x * .83);
        double hills = 5.2 + 2.5 * Math.cos(x * .19 + z * .22) + 2.3 * Math.cos(z * .31 - x * .12);
        if (shore > 1.0) return WATER + (int) Math.floor(.4 + Math.min(1, shore - 1) * hills);
        return WATER + (int) Math.floor(.35 - Math.min(6.2, (1 - shore) * 11));
    }

    /** Add the cliff only after all original camera angles have been captured. */
    void addWaterfall() {
        for (int x = -23; x <= -5; x++) {
            for (int z = -20; z <= 0; z++) {
                double r = Math.hypot((x + 16) / 11.0, (z + 10) / 10.0);
                if (r > 1) continue;
                int top = WATER + (int) Math.floor(12 * (1 - r * r) + random.nextDouble() * 1.4);
                boolean stream = x >= -12 && (z == -11 || z == -10);
                if (stream || x >= -12 && (z == -12 || z == -9)) {
                    if (x > -9) continue;
                    top = WATER + (stream ? 6 : 7);
                }
                for (int h = WATER - 6; h <= top; h++) {
                    Block stone = random.nextInt(5) == 0 ? Blocks.ANDESITE : Blocks.STONE;
                    if (h == top && !stream) stone = random.nextBoolean() ? Blocks.MOSS_BLOCK : Blocks.MOSSY_COBBLESTONE;
                    put(x, h, z, stone);
                }
                if (!stream && random.nextInt(5) == 0) put(x, top + 1, z, Blocks.FERN);
            }
        }
        // Leave the sloping surface and the vertical sheet to vanilla fluid simulation.
        for (int z = -11; z <= -10; z++) {
            var source = new BlockPos(-12, WATER + 7, z);
            world.setBlockState(source, Blocks.WATER.getDefaultState(), Block.NOTIFY_ALL);
            world.scheduleFluidTick(source, Fluids.WATER, 1);
        }
    }

    private void tree(int x, int y, int z) {
        boolean spruce = random.nextInt(3) != 0;
        boolean birch = !spruce && random.nextBoolean();
        int height = (spruce ? 7 : 5) + random.nextInt(spruce ? 7 : 3);
        Block leaves = spruce ? Blocks.SPRUCE_LEAVES : birch ? Blocks.BIRCH_LEAVES : Blocks.OAK_LEAVES;
        for (int h = 0; h < height; h++) {
            put(x, y + h, z, spruce ? Blocks.SPRUCE_LOG : birch ? Blocks.BIRCH_LOG : Blocks.OAK_LOG);
        }
        for (int h = spruce ? 3 : height - 3; h <= height; h++) {
            int radius = spruce ? (height - h + 2) / 4 + (height - h) % 2 : Math.min(2, height - h + 1);
            for (int i = -radius; i <= radius; i++) {
                for (int j = -radius; j <= radius; j++) {
                    if (i == 0 && j == 0 && h < height) continue;
                    if (i * i + j * j > radius * radius + random.nextDouble() * 3) continue;
                    if (world.isAir(cursor.set(x + i, y + h, z + j))) put(x + i, y + h, z + j, leaves);
                }
            }
        }
    }

    private void put(int x, int y, int z, Block block) {
        world.setBlockState(cursor.set(x, y, z), block.getDefaultState(), Block.NOTIFY_LISTENERS | Block.FORCE_STATE);
    }
}
