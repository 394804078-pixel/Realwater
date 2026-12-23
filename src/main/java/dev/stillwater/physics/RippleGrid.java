package dev.stillwater.physics;

import java.util.Arrays;

/**
 * Local height perturbations about Minecraft's water surface, sampled every 25 cm.
 * The caller supplies the undisturbed depth and horizontal current. Integrate the
 * linear shallow-water equation D²h/Dt² = g div(depth grad h) and transport the
 * resulting displacement, vertical motion and foam with the supplied current.
 *
 * <p>Grid coordinates refer to sample centres. All public coordinates are local
 * to this moving window. Water heights and depths are in metres.</p>
 */
public final class RippleGrid {
    private static final float CELL = 0.25f;
    private static final float TICK = 0.05f;
    private static final float DT = TICK * 0.5f;
    private static final float WAVE_SCALE = 9.81f * DT * DT / (CELL * CELL);
    // Short surface waves cease speeding up in deep water. The cap also keeps
    // the Courant number <= 0.443, safely below the 2D limit of 1/sqrt(2).
    private static final float MAX_DEPTH = 2f;
    private static final float MAX_HEIGHT = 0.2f;

    private final int size;
    private final int stride;
    private final float[] depth;
    private final float[] travelX;
    private final float[] travelZ;
    private final float[] edge;
    private float[] h, nextH;
    private float[] dh, nextDh;
    private float[] froth, nextFroth;
    private boolean active;

    public RippleGrid(int size) {
        if (size < 1) throw new IllegalArgumentException("Grid size must be positive");
        this.size = size;
        // One ring of permanently dry ghost cells keeps face lookups branch-free.
        stride = size + 2;
        int count = stride * stride;
        depth = new float[count];
        travelX = new float[count];
        travelZ = new float[count];
        edge = new float[count];
        h = new float[count];
        dh = new float[count];
        froth = new float[count];
        nextH = new float[count];
        nextDh = new float[count];
        nextFroth = new float[count];

        // A sponge at the camera window, separate from reflective island shores.
        int border = Math.min(12, Math.max(1, size / 8));
        for (int z = 0; z < size; ++z) {
            for (int x = 0; x < size; ++x) {
                int distance = Math.min(Math.min(x, z), size - 1 - Math.max(x, z));
                float amount = Math.max(0f, 1f - (float) distance / border);
                edge[index(x, z)] = (float) Math.exp(-14f * DT * amount * amount);
            }
        }
    }

    private int index(int x, int z) {
        return (z + 1) * stride + x + 1;
    }

    public float height(int x, int z) { return h[index(x, z)]; }
    public float foam(int x, int z) { return froth[index(x, z)]; }

    /** Move the window origin by dx,dz samples. Exposed samples start dry. */
    public void shift(int dx, int dz) {
        if ((dx | dz) == 0) return;
        if (dx <= -size || dx >= size || dz <= -size || dz >= size) {
            Arrays.fill(depth, 0f);
            Arrays.fill(travelX, 0f);
            Arrays.fill(travelZ, 0f);
            clearMotion();
            return;
        }
        shiftField(depth, dx, dz);
        shiftField(travelX, dx, dz);
        shiftField(travelZ, dx, dz);
        shiftField(h, dx, dz);
        shiftField(dh, dx, dz);
        shiftField(froth, dx, dz);
    }

    private void shiftField(float[] field, int dx, int dz) {
        // Reuse the next time level as scratch, even for a diagonal move.
        int width = size - Math.abs(dx);
        int rows = size - Math.abs(dz);
        int from = index(Math.max(dx, 0), Math.max(dz, 0));
        int to = index(Math.max(-dx, 0), Math.max(-dz, 0));
        Arrays.fill(nextH, 0f);
        for (int row = 0; row < rows; ++row) {
            System.arraycopy(field, from, nextH, to, width);
            from += stride;
            to += stride;
        }
        System.arraycopy(nextH, 0, field, 0, field.length);
    }

    /** Resting depth in metres, current in m/s. Setting a dry cell also drains it. */
    public void setCell(int x, int z, float depth, float vx, float vz) {
        int i = index(x, z);
        if (depth <= 0f) {
            this.depth[i] = travelX[i] = travelZ[i] = 0f;
            h[i] = dh[i] = froth[i] = 0f;
            return;
        }
        this.depth[i] = Math.min(MAX_DEPTH, depth);
        travelX[i] = Math.clamp(vx, -3f, 3f) * (TICK / CELL);
        travelZ[i] = Math.clamp(vz, -3f, 3f) * (TICK / CELL);
    }

    /**
     * Deposit a compact disturbance with an opposite-sign rim. The radial
     * profile integrates to zero over a disk, avoiding continuous net filling.
     * Centre and radius in grid cells, signed peak displacement in metres.
     */
    public void impulse(float x, float z, float radius, float strength, float foam) {
        if (radius <= 0f) return;
        int x0 = Math.max(0, (int) Math.ceil(x - radius));
        int z0 = Math.max(0, (int) Math.ceil(z - radius));
        int x1 = Math.min(size - 1, (int) Math.floor(x + radius));
        int z1 = Math.min(size - 1, (int) Math.floor(z + radius));
        float inverseR2 = 1f / (radius * radius);
        for (int j = z0; j <= z1; ++j) {
            for (int k = x0; k <= x1; ++k) {
                int i = index(k, j);
                if (depth[i] <= 0f) continue;
                float r2 = ((k - x) * (k - x) + (j - z) * (j - z)) * inverseR2;
                if (r2 >= 1f) continue;
                float weight = (1f - r2) * (1f - r2);
                h[i] = limit(h[i] + strength * weight * (1f - 4f * r2));
                froth[i] = Math.clamp(froth[i] + foam * weight, 0f, 1f);
                active = true;
            }
        }
    }

    /** One Minecraft tick. This path does not allocate. */
    public void step() {
        if (!active) return;
        propagate();
        propagate();
        transport();
    }

    private static float limit(float value) {
        return Math.clamp(value, -MAX_HEIGHT, MAX_HEIGHT);
    }

    private void clearMotion() {
        Arrays.fill(h, 0f);
        Arrays.fill(dh, 0f);
        Arrays.fill(froth, 0f);
        active = false;
    }

    private void swap() {
        float[] tmp = h; h = nextH; nextH = tmp;
        tmp = dh; dh = nextDh; nextDh = tmp;
        tmp = froth; froth = nextFroth; nextFroth = tmp;
    }

    private void propagate() {
        // Symplectic update. dh is the vertical rate multiplied by DT.
        // Adjacent cells use the same face depth, so fluxes cancel exactly
        // in pairs. Dry neighbours set it to zero and reflect the pulse.
        for (int z = 0; z < size; ++z) {
            int first = index(0, z);
            for (int i = first; i < first + size; ++i) {
                float d = depth[i];
                if (d == 0f) {
                    nextH[i] = nextDh[i] = nextFroth[i] = 0f;
                    continue;
                }
                float west = Math.min(d, depth[i - 1]);
                float east = Math.min(d, depth[i + 1]);
                float north = Math.min(d, depth[i - stride]);
                float south = Math.min(d, depth[i + stride]);
                float height = h[i];
                float flux = west * (h[i - 1] - height) + east * (h[i + 1] - height)
                        + north * (h[i - stride] - height) + south * (h[i + stride] - height);
                float kick = WAVE_SCALE * flux;
                float velocity = limit(dh[i] * .982f + kick);
                float absorb = edge[i];
                nextDh[i] = velocity * absorb;
                // Mild high-frequency damping suppresses grid-scale ringing.
                nextH[i] = limit((height + velocity + .075f * kick) * (.996f * absorb));

                float f = froth[i];
                float spread = west * (froth[i - 1] - f) + east * (froth[i + 1] - f)
                        + north * (froth[i - stride] - f) + south * (froth[i + stride] - f);
                nextFroth[i] = (f + .009f * spread) * (.979f * absorb);
            }
        }
        swap();
    }

    private void transport() {
        // Semi-Lagrangian backtrace, at most 0.6 cells per axis each tick.
        // Reject dry samples along both axes to prevent diagonal corner leaks.
        boolean moving = false;
        for (int z = 0; z < size; ++z) {
            int first = index(0, z);
            for (int i = first; i < first + size; ++i) {
                float x = travelX[i], y = travelZ[i];
                float a = h[i], b = dh[i], c = froth[i];
                if (x != 0f || y != 0f) {
                    int ix = i + (x > 0f ? -1 : 1);
                    int iz = i + (y > 0f ? -stride : stride);
                    float u = depth[ix] > 0f ? Math.abs(x) : 0f;
                    float v = depth[iz] > 0f ? Math.abs(y) : 0f;
                    int diagonal = ix + iz - i;
                    if (depth[diagonal] == 0f) diagonal = i;
                    float center = (1f - u) * (1f - v), wx = u * (1f - v), wz = v * (1f - u), corner = u * v;
                    a = center * a + wx * h[ix] + wz * h[iz] + corner * h[diagonal];
                    b = center * b + wx * dh[ix] + wz * dh[iz] + corner * dh[diagonal];
                    c = center * c + wx * froth[ix] + wz * froth[iz] + corner * froth[diagonal];
                }
                nextH[i] = a;
                nextDh[i] = b;
                nextFroth[i] = c;
                moving |= Math.abs(a) > 1e-6f || Math.abs(b) > 1e-6f || c > 1e-5f;
            }
        }
        swap();
        if (!moving) clearMotion();
    }
}
