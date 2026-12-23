package dev.stillwater.liquid;

import java.util.Arrays;

/**
 * Free-surface 3-D FLIP solver. All coordinates are in blocks relative to a fixed
 * integer origin. The solver has no client, GPU or world dependencies.
 *
 * The liquid volume lives on Lagrangian particles. A staggered Eulerian grid
 * projects their velocity onto a divergence-free field in occupied cells.
 * Only touched grid cells participate in each step.
 */
public final class FlipSolver implements LiquidEngine {
    public static final int RES = 3;
    public static final int PER_METER = RES * 2;
    public static final int PER_CUBE = PER_METER * PER_METER * PER_METER;
    public static final int FULL = (1 << (RES * RES * RES)) - 1;
    public static final float STEP = 1f / 50f;
    private static final float H = 1f / RES;
    private static final float R = .076f;
    private static final float SEPARATION = .168f;
    private static final float GRAVITY = 24f;
    private static final float MAX_SPEED = 31f;

    public final int width, height, length, capacity;
    private final int nx, ny, nz, sy, sz;
    private final float[] x, y, z, vx, vy, vz;
    private final float[] oldX, oldY, oldZ;
    private final int[] head, next, active, touched, blocks;
    private final byte[] solid, dirty;
    private final float[] mass;
    private final Face u, v, w;
    private int count, activeCount, touchedCount;
    private int escaped;
    private int random = 0x2db48e3f;
    private double simTime;
    private float flipRatio = .962f;
    private int iterations = 16;

    public FlipSolver(int width, int height, int length, int capacity) {
        if (width < 4 || height < 4 || length < 4 || capacity < 1)
            throw new IllegalArgumentException("Invalid liquid domain");
        this.width = width;
        this.height = height;
        this.length = length;
        this.capacity = capacity;
        // Two ghost cells on every face for collision and interpolation queries.
        nx = RES * width + 4;
        ny = RES * height + 4;
        nz = RES * length + 4;
        sy = nx;
        sz = nx * ny;
        int cells = sz * nz;
        head = new int[cells];
        Arrays.fill(head, -1);
        solid = new byte[cells];
        dirty = new byte[cells];
        mass = new float[cells];
        touched = new int[cells];
        blocks = new int[width * height * length];
        active = new int[capacity];
        next = new int[capacity];
        x = new float[capacity];
        y = new float[capacity];
        z = new float[capacity];
        vx = new float[capacity];
        vy = new float[capacity];
        vz = new float[capacity];
        oldX = new float[capacity];
        oldY = new float[capacity];
        oldZ = new float[capacity];
        u = new Face(cells, 1);
        v = new Face(cells, sy);
        w = new Face(cells, sz);
    }

    public int size() { return count; }
    public int escaped() { return escaped; }
    public double time() { return simTime; }
    public float x(int i) { return x[i]; }
    public float y(int i) { return y[i]; }
    public float z(int i) { return z[i]; }
    public float vx(int i) { return vx[i]; }
    public float vy(int i) { return vy[i]; }
    public float vz(int i) { return vz[i]; }
    // Surface samples use the same two-cell padded indexing as the solver.
    boolean hasBed(int i) { return solid[i]==0 && solid[i-sy]!=0; }
    boolean inAir(int i) { return solid[i]==0 && solid[i-sy]==0; }
    public float speedSquared(int i) { return vx[i]*vx[i] + vy[i]*vy[i] + vz[i]*vz[i]; }
    public void setFlipRatio(float ratio) { flipRatio = Math.clamp(ratio, 0f, 1f); }
    public void setPressureIterations(int n) { iterations = Math.clamp(n, 5, 60); }

    private float noise() {
        int n = random;
        n ^= n << 13;
        n ^= n >>> 17;
        random = n ^ n << 5;
        return (random >>> 8) * (1f / 16777216f) - .5f;
    }

    private int at(float px, float py, float pz) {
        return ((int)(px * RES) + 2) + ((int)(py * RES) + 2) * sy + ((int)(pz * RES) + 2) * sz;
    }

    private boolean inside(float px, float py, float pz) {
        return px >= 0 && py >= 0 && pz >= 0 && px < width && py < height && pz < length;
    }

    /** Each bit marks one 1/3 block solid voxel, ordered x + 3*y + 9*z. */
    public void block(int bx, int by, int bz, int mask) {
        if (bx < 0 || by < 0 || bz < 0 || bx >= width || by >= height || bz >= length) return;
        int b = bx + width * (by + height * bz);
        if (blocks[b] == mask) return;
        blocks[b] = mask;
        int i = at(bx, by, bz);
        for (int k = 0; k < RES; ++k)
            for (int j = 0; j < RES; ++j)
                for (int l = 0; l < RES; ++l) {
                    solid[i + k*sz + j*sy + l] = (byte)(mask & 1);
                    mask >>>= 1;
                }
    }

    public void terrain(int[] masks) {
        if (masks.length != blocks.length) throw new IllegalArgumentException("Wrong collision domain");
        for (int i = 0; i < blocks.length; ++i)
            if (blocks[i] != masks[i]) block(i % width, i / width % height, i / (width * height), masks[i]);
    }

    public boolean blocked(float px, float py, float pz) {
        return !inside(px, py, pz) || solid[at(px, py, pz)] != 0;
    }

    public boolean add(float px, float py, float pz, float dx, float dy, float dz) {
        if (count == capacity || blocked(px, py, pz)) return false;
        int i = count++;
        x[i] = oldX[i] = px; y[i] = oldY[i] = py; z[i] = oldZ[i] = pz;
        vx[i] = dx; vy[i] = dy; vz[i] = dz;
        return true;
    }

    /** Seed a resting volume at eight particles per full fluid cell. */
    public int fill(float x0, float y0, float z0, float sx, float sy, float sz) {
        int before = count;
        int lx = Math.min(width * PER_METER, Math.round(sx * PER_METER));
        int ly = Math.min(height * PER_METER, Math.round(sy * PER_METER));
        int lz = Math.min(length * PER_METER, Math.round(sz * PER_METER));
        for (int j = 0; j < ly && count < capacity; ++j)
            for (int k = 0; k < lz; ++k)
                for (int i = 0; i < lx; ++i)
                    add(x0 + (i + .5f + .07f * noise()) / PER_METER,
                            y0 + (j + .5f + .07f * noise()) / PER_METER,
                            z0 + (k + .5f + .07f * noise()) / PER_METER, 0, 0, 0);
        return count - before;
    }

    /** A stratified jet. Flux and cross-section set inlet velocity through Q=A*v. */
    public int jet(float cx, float cy, float cz, int amount, float flux) {
        int before = count;
        float radius = Math.clamp((float)Math.sqrt(flux / (Math.PI * 14)), .19f, .495f);
        float fallSpeed = Math.clamp(flux / ((float)Math.PI * radius * radius), 2f, 19f);
        float angle = noise() * 6.2831853f;
        for (int i = 0; i < amount && count < capacity; i++) {
            float r = radius * (float)Math.sqrt((i + .5f) / amount);
            angle += 2.3999632f;
            float dx = r * (float)Math.cos(angle);
            float dz = r * (float)Math.sin(angle);
            float offset = noise() * fallSpeed * STEP;
            add(cx + dx, cy + offset, cz + dz, .22f * noise(), -fallSpeed * (.98f + .04f * noise()), .22f * noise());
        }
        return count - before;
    }

    private void remove(int i) {
        int j = --count;
        x[i] = x[j]; y[i] = y[j]; z[i] = z[j];
        oldX[i] = oldX[j]; oldY[i] = oldY[j]; oldZ[i] = oldZ[j];
        vx[i] = vx[j]; vy[i] = vy[j]; vz[i] = vz[j];
    }

    public int drain(float px, float py, float pz, float radius) {
        int before = count;
        for (int i = count - 1; i >= 0; --i) {
            float dx = x[i] - px, dy = y[i] - py, dz = z[i] - pz;
            if (dx*dx + dy*dy + dz*dz <= radius * radius) remove(i);
        }
        return before - count;
    }

    /** Pressure impulse due to a local explosion. Confined liquid can only escape through openings. */
    public void burst(float px, float py, float pz, float strength, float radius) {
        for (int i = 0; i < count; ++i) {
            float dx = x[i]-px, dy = y[i]-py, dz = z[i]-pz;
            float d2 = dx*dx + dy*dy + dz*dz;
            if (d2 > radius * radius) continue;
            float d = (float)Math.sqrt(d2 + .025f);
            float force = strength * Math.max(0, 1f - d / radius) * (1f + .33f * noise());
            vx[i] += force * (dx / d + noise() * .42f);
            vz[i] += force * (dz / d + noise() * .42f);
            vy[i] += force * (.95f + .53f * dy / d);
        }
    }

    /** One-way coupling to the player's and other moving entities' swept volumes. */
    public void displace(float cx, float cy, float cz, float rx, float ry, float rz,
                         float dx, float dy, float dz) {
        for (int i = 0; i < count; ++i) {
            float a = (x[i] - cx) / rx, b = (y[i] - cy) / ry, c = (z[i] - cz) / rz;
            float d2 = a*a + b*b + c*c;
            if (d2 >= 1) continue;
            float d = Math.max(.01f, (float)Math.sqrt(d2));
            float kick = (1-d) * (5.5f + Math.min(Math.abs(dy), 10));
            vx[i] += a / d * kick + .4f * (dx - vx[i]);
            vy[i] += b / d * kick + .4f * (dy - vy[i]);
            vz[i] += c / d * kick + .4f * (dz - vz[i]);
        }
    }

    public void step() {
        simTime += STEP;
        if (count == 0) return;
        advect();
        buildNeighbors();
        separate();
        clearNeighbors();
        transferToGrid();
        project();
        transferToParticles();
        clearNeighbors();
        for (int k = 0; k < touchedCount; ++k) {
            int i = touched[k];
            dirty[i] = 0;
            mass[i] = 0;
            u.clear(i); v.clear(i); w.clear(i);
        }
        touchedCount = 0;
    }

    // A changed obstacle can engulf an existing particle. Move it to the nearest
    // exposed cell, preferring upward displacement to loss of volume.
    private boolean eject(int i) {
        for (int k = 1; k <= RES * 3; ++k) {
            float d = k * H;
            if (!blocked(x[i], y[i]+d, z[i])) { y[i] += d; return true; }
            if (!blocked(x[i]-d, y[i], z[i])) { x[i] -= d; return true; }
            if (!blocked(x[i]+d, y[i], z[i])) { x[i] += d; return true; }
            if (!blocked(x[i], y[i], z[i]-d)) { z[i] -= d; return true; }
            if (!blocked(x[i], y[i], z[i]+d)) { z[i] += d; return true; }
            if (!blocked(x[i], y[i]-d, z[i])) { y[i] -= d; return true; }
        }
        return false;
    }

    private void advect() {
        for (int i = count - 1; i >= 0; --i) {
            if (blocked(x[i], y[i], z[i]) && !eject(i)) {
                remove(i); escaped++; continue;
            }
            float px = oldX[i] = x[i], py = oldY[i] = y[i], pz = oldZ[i] = z[i];
            float dx = vx[i], dy = vy[i] - GRAVITY * STEP, dz = vz[i];
            float speed2 = dx*dx + dy*dy + dz*dz;
            if (speed2 > MAX_SPEED * MAX_SPEED) {
                float f = MAX_SPEED / (float)Math.sqrt(speed2);
                dx *= f; dy *= f; dz *= f;
            }
            // Limit motion per collision query to less than half a cell. This
            // catches even an explosive jet moving through a one-voxel door.
            int n = 1 + (int)(Math.max(Math.abs(dx), Math.max(Math.abs(dy), Math.abs(dz))) * (STEP * RES * 2));
            float dt = STEP / n;
            for (int s = 0; s < n; s++) {
                int q = at(px, py, pz);
                float tx = px + dx * dt;
                if (dx < 0 && solid[q-1] != 0 && tx < (int)(px*RES)*H + R) {
                    tx = (int)(px*RES)*H + R; dx = 0;
                } else if (dx > 0 && solid[q+1] != 0 && tx > ((int)(px*RES)+1)*H - R) {
                    tx = ((int)(px*RES)+1)*H - R; dx = 0;
                }
                px = tx;
                q = at(px, py, pz);
                float ty = py + dy * dt;
                if (dy < 0 && solid[q-sy] != 0 && ty < (int)(py*RES)*H + R) {
                    ty = (int)(py*RES)*H + R;
                    // Let the pressure solve redirect incoming momentum into the open faces.
                    dx *= .998f; dz *= .998f;
                } else if (dy > 0 && solid[q+sy] != 0 && ty > ((int)(py*RES)+1)*H - R) {
                    ty = ((int)(py*RES)+1)*H - R;
                }
                py = ty;
                q = at(px, py, pz);
                float tz = pz + dz * dt;
                if (dz < 0 && solid[q-sz] != 0 && tz < (int)(pz*RES)*H + R) {
                    tz = (int)(pz*RES)*H + R; dz = 0;
                } else if (dz > 0 && solid[q+sz] != 0 && tz > ((int)(pz*RES)+1)*H - R) {
                    tz = ((int)(pz*RES)+1)*H - R; dz = 0;
                }
                pz = tz;
                if (!inside(px, py, pz)) break;
            }
            if (!inside(px, py, pz)) {
                remove(i); escaped++; continue;
            }
            x[i] = px; y[i] = py; z[i] = pz;
            vx[i] = dx; vy[i] = dy; vz[i] = dz;
        }
    }

    private void buildNeighbors() {
        for (int i = 0; i < count; ++i) {
            int q = at(x[i], y[i], z[i]);
            if (head[q] < 0) active[activeCount++] = q;
            next[i] = head[q];
            head[q] = i;
        }
    }

    private void clearNeighbors() {
        for (int i = 0; i < activeCount; ++i) head[active[i]] = -1;
        activeCount = 0;
    }

    // Pairwise volume regularization reduces clumping of particles that share
    // a cell. Equal and opposite offsets preserve the centre of mass.
    private void separate() {
        for (int i = 0; i < count; ++i) {
            float px = x[i], py = y[i], pz = z[i];
            int low = at(px - SEPARATION, py - SEPARATION, pz - SEPARATION);
            int ix = (int)((px+SEPARATION)*RES) - (int)((px-SEPARATION)*RES);
            int iy = ((int)((py+SEPARATION)*RES) - (int)((py-SEPARATION)*RES)) * sy;
            int iz = ((int)((pz+SEPARATION)*RES) - (int)((pz-SEPARATION)*RES)) * sz;
            for (int k = 0; k <= iz; k += sz)
                for (int j = 0; j <= iy; j += sy)
                    for (int q = low+k+j; q <= low+k+j+ix; q++) {
                        for (int m = head[q]; m > i; m = next[m]) {
                            float a = px-x[m], b = py-y[m], c = pz-z[m];
                            float r2 = a*a + b*b + c*c;
                            if (r2 >= SEPARATION * SEPARATION || r2 <= 1e-10f) continue;
                            float t = .42f * (SEPARATION / (float)Math.sqrt(r2) - 1f);
                            a *= t; b *= t; c *= t;
                            if (!blocked(px+a, py+b, pz+c)) { px += a; py += b; pz += c; }
                            if (!blocked(x[m]-a, y[m]-b, z[m]-c)) { x[m] -= a; y[m] -= b; z[m] -= c; }
                        }
                    }
            int q = at(px, py, pz);
            float a = (int)(px*RES)*H, b = (int)(py*RES)*H, c = (int)(pz*RES)*H;
            if (solid[q-1] != 0) px = Math.max(px, a+R);
            if (solid[q+1] != 0) px = Math.min(px, a+H-R);
            if (solid[q-sy] != 0) py = Math.max(py, b+R);
            if (solid[q+sy] != 0) py = Math.min(py, b+H-R);
            if (solid[q-sz] != 0) pz = Math.max(pz, c+R);
            if (solid[q+sz] != 0) pz = Math.min(pz, c+H-R);
            x[i] = px; y[i] = py; z[i] = pz;
        }
    }

    private void mark(int i) {
        if (dirty[i] == 0) {
            dirty[i] = 1;
            touched[touchedCount++] = i;
        }
    }

    private final class Face {
        final float[] vel, weight, before;
        final int stride;
        Face(int cells, int stride) {
            this.stride = stride;
            vel = new float[cells];
            weight = new float[cells];
            before = new float[cells];
        }
        void clear(int i) { vel[i] = weight[i] = before[i] = 0; }
        void put(int i, float value, float a) {
            mark(i);
            vel[i] += a * value;
            weight[i] += a;
        }
        void scatter(float a, float b, float c, float velocity) {
            int i = (int)a + (int)b * sy + (int)c * sz;
            a -= (int)a; b -= (int)b; c -= (int)c;
            float ab = (1-a)*(1-b), xb = a*(1-b), ay = (1-a)*b, xy = a*b;
            put(i, velocity, ab*(1-c)); put(i+1, velocity, xb*(1-c));
            put(i+sy, velocity, ay*(1-c)); put(i+sy+1, velocity, xy*(1-c));
            put(i+sz, velocity, ab*c); put(i+sz+1, velocity, xb*c);
            put(i+sz+sy, velocity, ay*c); put(i+sz+sy+1, velocity, xy*c);
        }
        void normalize(int i) {
            if (weight[i] <= 0) return;
            vel[i] /= weight[i];
            before[i] = vel[i];
            if (solid[i] != 0 || solid[i-stride] != 0) vel[i] = 0;
        }
        // Evaluate PIC velocity minus FLIP times pre-projection velocity in one gather.
        float value(int i, float f) { return vel[i] - f * before[i]; }
        float gather(float a, float b, float c, float original, float f) {
            int i = (int)a + (int)b * sy + (int)c * sz;
            a -= (int)a; b -= (int)b; c -= (int)c;
            float ab = (1-a)*(1-b), xb = a*(1-b), ay = (1-a)*b, xy = a*b;
            float lo = ab*value(i, f) + xb*value(i+1, f) + ay*value(i+sy, f) + xy*value(i+sy+1, f);
            float hi = ab*value(i+sz, f) + xb*value(i+sz+1, f)
                    + ay*value(i+sy+sz, f) + xy*value(i+sy+sz+1, f);
            return f * original + (1-c)*lo + c*hi;
        }
    }

    private void density(float a, float b, float c) {
        int i = (int)a + (int)b * sy + (int)c * sz;
        a -= (int)a; b -= (int)b; c -= (int)c;
        float ab = (1-a)*(1-b), xb = a*(1-b), ay = (1-a)*b, xy = a*b;
        mark(i); mark(i+1); mark(i+sy); mark(i+sy+1);
        mark(i+sz); mark(i+sz+1); mark(i+sz+sy); mark(i+sz+sy+1);
        mass[i] += ab*(1-c); mass[i+1] += xb*(1-c);
        mass[i+sy] += ay*(1-c); mass[i+sy+1] += xy*(1-c);
        mass[i+sz] += ab*c; mass[i+sz+1] += xb*c;
        mass[i+sz+sy] += ay*c; mass[i+sz+sy+1] += xy*c;
    }

    private void transferToGrid() {
        for (int k = 0; k < count; ++k) {
            float a = x[k] * RES + 1.5f;
            float b = y[k] * RES + 1.5f;
            float c = z[k] * RES + 1.5f;
            int i = at(x[k], y[k], z[k]);
            if (head[i] < 0) {
                head[i] = k;
                active[activeCount++] = i;
            }
            density(a, b, c);
            u.scatter(a+.5f, b, c, vx[k]);
            v.scatter(a, b+.5f, c, vy[k]);
            w.scatter(a, b, c+.5f, vz[k]);
        }
        for (int k = 0; k < touchedCount; ++k) {
            int i = touched[k];
            u.normalize(i); v.normalize(i); w.normalize(i);
        }
    }

    // In-place pressure projection on the six MAC faces. Air has zero pressure;
    // solid neighbours have zero normal velocity. The small divergence target
    // restores compressed volumes without drawing air into the free surface.
    private void project() {
        float[] a = u.vel, b = v.vel, c = w.vel;
        for (int pass = 0; pass < iterations; ++pass) {
            for (int k = 0; k < activeCount; ++k) {
                int i = active[k];
                int l = 1-solid[i-1], r = 1-solid[i+1];
                int d = 1-solid[i-sy], t = 1-solid[i+sy];
                int n = 1-solid[i-sz], f = 1-solid[i+sz];
                int open = l+r+d+t+n+f;
                if (open == 0) continue;
                float div = a[i+1]-a[i] + b[i+sy]-b[i] + c[i+sz]-c[i];
                float correct = Math.min(4f, Math.max(0f, (mass[i] - 7.5f) * .72f));
                float impulse = (correct - div) * 1.64f / open;
                a[i] -= l*impulse; a[i+1] += r*impulse;
                b[i] -= d*impulse; b[i+sy] += t*impulse;
                c[i] -= n*impulse; c[i+sz] += f*impulse;
            }
        }
    }

    private void transferToParticles() {
        for (int i = 0; i < count; ++i) {
            float a = x[i] * RES + 1.5f;
            float b = y[i] * RES + 1.5f;
            float c = z[i] * RES + 1.5f;
            float f = flipRatio;
            float descent=-vy[i];
            float horizontal=vx[i]*vx[i]+vz[i]*vz[i];
            vx[i] = u.gather(a+.5f, b, c, vx[i], f);
            vy[i] = v.gather(a, b+.5f, c, vy[i], f);
            vz[i] = w.gather(a, b, c+.5f, vz[i], f);
            // Suppress residual inward velocities on solid contacts.
            int q = at(x[i], y[i], z[i]);
            if ((vy[i] < 0 && solid[q-sy] != 0 && b-(int)(b+.5f) < -.24f)
                    || (vy[i] > 0 && solid[q+sy] != 0 && b-(int)(b+.5f) > .24f)) vy[i] = 0;
            // Redirect a fraction of the incident energy into the exposed
            // edge of an oblique impact, even on the coarser CPU grid.
            if(descent>2.7f && horizontal>.8f && descent+vy[i]>2 && solid[q+sy]==0
                    && (solid[q-sy]!=0 || mass[q]>1.2f)){
                float loss=horizontal+descent*descent-speedSquared(i);
                float exposed=Math.clamp((6.7f-mass[q])*.25f,0f,1f);
                float turn=Math.clamp((descent+vy[i]-2)*.43f,0f,1f);
                if(loss>0) vy[i]=Math.max(vy[i],exposed*turn*.66f*
                        Math.min(7f,Math.min(descent,(float)Math.sqrt(loss))));
            }
        }
    }

    /** Pack previous and current positions into a reusable render snapshot. */
    public void snapshot(float[] data) {
        for (int i = 0, j = 0; i < count; i++) {
            data[j++] = oldX[i]; data[j++] = oldY[i]; data[j++] = oldZ[i];
            data[j++] = x[i]; data[j++] = y[i]; data[j++] = z[i];
        }
    }
}
