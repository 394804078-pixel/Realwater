package dev.stillwater.physics;

import java.util.Random;

/** Deterministic checks, runnable with plain Java 21 and no game or testing framework. */
public final class RippleGridTest {
    private static void check(boolean condition, String message) {
        if (!condition) throw new AssertionError(message);
    }

    private static RippleGrid pool(int size, float depth, float vx, float vz) {
        RippleGrid g = new RippleGrid(size);
        for (int z = 0; z < size; z++) {
            for (int x = 0; x < size; x++) g.setCell(x, z, depth, vx, vz);
        }
        return g;
    }

    private static void equilibriumAndDepth() {
        var still = pool(96, 2f, 0f, 0f);
        var shoal = pool(96, .4f, 0f, 0f);
        for (int j = 0; j < 100; ++j) still.step();
        check(still.height(48, 48) == 0 && still.foam(48, 48) == 0, "spontaneous motion");
        still.impulse(48, 48, 5, -.10f, .8f);
        shoal.impulse(48, 48, 5, -.10f, .8f);
        float deepArrival = 0, shallowArrival = 0, shortArrival = 0;
        for (int t = 0; t < 14; ++t) {
            still.step();
            shoal.step();
            deepArrival = Math.max(deepArrival, Math.abs(still.height(60, 48)));
            shallowArrival = Math.max(shallowArrival, Math.abs(shoal.height(60, 48)));
            shortArrival = Math.max(shortArrival, Math.abs(shoal.height(54, 48)));
            check(Math.abs(still.height(60, 48) - still.height(48, 60)) < 1e-6f, "anisotropic wave");
        }
        // Over 0.7 s, the two wavefronts should reach about 3.1 m and 1.4 m.
        check(deepArrival > .001 && shortArrival > .001, "missing propagating front");
        check(shallowArrival < deepArrival * .05, "depth has no effect on propagation speed");
        System.out.printf("3 m receiver peak in 0.7 s, deep %.5f m, shallow %.5f m%n", deepArrival, shallowArrival);
    }

    private static void shoreReflection() {
        var wall = pool(96, 1.6f, 0, 0);
        var image = pool(96, 1.6f, 0, 0);
        for (int z = 0; z < 96; ++z) wall.setCell(48, z, 0, 0, 0);
        wall.impulse(38, 48, 5, .08f, .8f);
        image.impulse(38, 48, 5, .08f, .8f);
        // Reflect across the face between samples 47 and 48.
        image.impulse(57, 48, 5, .08f, .8f);
        float reflected = 0;
        for (int t = 0; t < 30; ++t) {
            wall.step();
            image.step();
            if (t > 15) reflected = Math.max(reflected, Math.abs(wall.height(42, 48)));
            check(Math.abs(wall.height(42, 48) - image.height(42, 48)) < 1e-5, "incorrect reflection");
            check(wall.height(49, 48) == 0 && wall.foam(49, 48) == 0, "wall transmitted a disturbance");
        }
        check(reflected > .001f, "no returning wave");

        var corner = new RippleGrid(12);
        corner.setCell(4, 4, 1, 3, 3);
        corner.setCell(5, 5, 1, 3, 3);
        corner.impulse(4, 4, 1, .08f, 1f);
        corner.step();
        check(corner.height(5, 5) == 0 && corner.foam(5, 5) == 0, "diagonal leak");
    }

    private static void currentTransport() {
        var g = pool(96, 1, 2, -1);
        g.impulse(48, 48, 4, 0, 1);
        for (int t = 0; t < 20; ++t) g.step();
        double xSum = 0, zSum = 0, total = 0;
        for (int z = 0; z < 96; ++z) {
            for (int x = 0; x < 96; ++x) {
                float f = g.foam(x, z);
                xSum += x * f;
                zSum += z * f;
                total += f;
                check(g.height(x, z) == 0, "background flow caused spontaneous waves");
            }
        }
        check(total > 0 && g.foam(56, 44) < .5, "foam should diffuse and decay");
        check(Math.abs(xSum / total - 56) < .01 && Math.abs(zSum / total - 44) < .01, "wrong drift");
        System.out.printf("1 s foam drift (%.3f, %.3f) m%n", (xSum / total - 48) / 4, (zSum / total - 48) / 4);
    }

    private static void movingWindow() {
        var moved = pool(64, 1.5f, 1f, -.5f);
        var fixed = pool(64, 1.5f, 1f, -.5f);
        moved.impulse(32, 32, 4, .08f, .7f);
        fixed.impulse(32, 32, 4, .08f, .7f);
        moved.step();
        fixed.step();
        moved.shift(-5, 4);
        for (int i = 0; i < 6; ++i) {
            moved.step();
            fixed.step();
            check(moved.height(36, 29) == fixed.height(31, 33), "physical location changed");
            check(moved.foam(36, 29) == fixed.foam(31, 33), "foam location changed");
        }
        moved.impulse(2, 32, 1, .1f, 1f);
        check(moved.height(2, 32) == 0 && moved.foam(2, 32) == 0, "new cells must start dry");
        moved.shift(64, 0);
        check(moved.height(36, 29) == 0 && moved.foam(36, 29) == 0, "teleport retained motion");
    }

    private static void stress() {
        var g = new RippleGrid(56);
        var random = new Random(241419);
        float peak = 0;
        for (int t = 0; t < 1800; t++) {
            if (t < 1100) {
                for (int j = 0; j < (t == 0 ? 56 * 56 : 8); ++j) {
                    int x = t == 0 ? j % 56 : random.nextInt(56);
                    int z = t == 0 ? j / 56 : random.nextInt(56);
                    g.setCell(x, z, random.nextFloat() * 6f - .6f,
                            random.nextFloat() * 6f - 3f, random.nextFloat() * 6f - 3f);
                }
                g.impulse(random.nextInt(56), random.nextInt(56), 4, random.nextBoolean() ? .09f : -.09f, .7f);
            }
            g.step();
            for (int z = 0; z < 56; ++z) {
                for (int x = 0; x < 56; ++x) {
                    float a = Math.abs(g.height(x, z)), foam = g.foam(x, z);
                    check(a <= .200001f && foam >= 0 && foam <= 1.00001f, "unbounded or non-finite result");
                    if (t > 1750) peak = Math.max(peak, a);
                }
            }
        }
        System.out.printf("Peak residual after 32.5 s without forcing: %.6g m%n", peak);
        check(peak < .0001f, "residual waves persisted");
    }

    public static void main(String[] args) {
        equilibriumAndDepth();
        shoreReflection();
        currentTransport();
        movingWindow();
        stress();
        System.out.println("RippleGrid checks passed");
        if (args.length > 0 && args[0].equals("--benchmark")) {
            for (int n : new int[]{128, 160}) {
                var g = pool(n, 1.7f, 1.5f, -.8f);
                long start = 0;
                for (int i = 0; i < 800; ++i) {
                    if (i == 200) start = System.nanoTime();
                    g.impulse(64, 64, 4, .06f, .4f);
                    g.step();
                }
                System.out.printf("%dx%d grid, all samples flowing: %.3f ms/tick%n", n, n,
                        (System.nanoTime() - start) / 600e6);
            }
        }
    }
}
