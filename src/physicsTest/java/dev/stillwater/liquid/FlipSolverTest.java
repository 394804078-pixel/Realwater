package dev.stillwater.liquid;

import java.util.Locale;
import static dev.stillwater.liquid.FlipSolver.FULL;

/** Deterministic reproducers for the three reference mechanisms, independent of rendering. */
public final class FlipSolverTest {
    private static void require(boolean ok, String message) {
        if (!ok) throw new AssertionError(message);
    }

    private static void floor(FlipSolver s) {
        for (int z = 0; z < s.length; z++)
            for (int x = 0; x < s.width; x++) s.block(x, 0, z, FULL);
    }

    private static void checkParticles(FlipSolver s) {
        for (int i = 0; i < s.size(); ++i) {
            require(Float.isFinite(s.speedSquared(i)), "non-finite particle");
            require(!s.blocked(s.x(i), s.y(i), s.z(i)), "particle inside a collider");
            require(s.y(i) >= 1, "tunnelled through floor");
        }
    }

    private static void tank(FlipSolver s, int x0, int y0, int z0, int sx, int sy, int sz) {
        for (int z = z0; z < z0 + sz; z++)
            for (int x = x0; x < x0 + sx; x++)
                for (int y = y0; y < y0 + sy; y++)
                    if (y == y0 || x == x0 || x == x0+sx-1 || z == z0 || z == z0+sz-1)
                        s.block(x,y,z,FULL);
    }

    private static void door() {
        FlipSolver s = new FlipSolver(20, 12, 24, 12000);
        floor(s);
        tank(s, 5, 0, 4, 9, 8, 8);
        // Closed door has just one solid sublayer across its width.
        for (int y = 1; y <= 2; y++) s.block(9, y, 11, 511);
        int volume = s.fill(6, 1, 5, 7, 1, 6);
        require(volume == 42*FlipSolver.PER_CUBE, "wrong seeded volume");
        for (int i = 0; i < 90; ++i) s.step();
        checkParticles(s);
        for (int i = 0; i < s.size(); i++) require(s.z(i) < 11, "closed door leaked");
        // Rotate the door 90 degrees so that it occupies the left jamb only.
        int jamb = 0;
        for (int i = 0; i < 27; i+=3) jamb |= 1 << i;
        for (int y = 1; y <= 2; y++) s.block(9, y, 11, jamb);
        for (int i = 0; i < 100; ++i) s.step();
        checkParticles(s);
        int outside = 0;
        float leading = 0;
        for (int i = 0; i < s.size(); ++i) {
            if (s.z(i) > 12) outside++;
            leading = Math.max(leading, s.z(i));
        }
        System.out.printf(Locale.ROOT,"Door: closed 0, open %d / %d outside, runout %.2f blocks%n", outside, volume, leading-12);
        require(s.size() == volume && s.escaped() == 0, "lost volume");
        require(outside > 100 && leading > 13, "water failed to flow through open door");
    }

    private static void glass() {
        FlipSolver s = new FlipSolver(18, 16, 22, 10000);
        floor(s);
        tank(s, 5, 6, 4, 6, 5, 5);
        tank(s, 4, 1, 8, 8, 4, 8);
        int n = s.fill(6, 7, 5, 4, 2.5f, 3);
        for (int i = 0; i < 50; ++i) s.step();
        for (int i = 0; i < s.size(); i++) require(s.y(i) >= 7, "closed glass leaked");
        for (int x = 7; x < 9; ++x)
            for (int y = 7; y < 9; ++y) s.block(x, y, 8, 0);
        int suspended = 0;
        for (int i = 0; i < 120; ++i) {
            s.step();
            if (i % 20 == 0) checkParticles(s);
            int airborne = 0;
            for (int j = 0; j < s.size(); ++j) if (s.y(j) > 5 && s.y(j) < 6.9 && s.z(j) > 9) airborne++;
            suspended = Math.max(suspended, airborne);
        }
        int bottom = 0;
        for (int i = 0; i < s.size(); ++i)
            if (s.y(i) < 5 && s.z(i) >= 9 && s.z(i) < 15 && s.x(i) > 5 && s.x(i) < 11) bottom++;
        System.out.printf("Glass: max airborne %d, received %d / %d%n", suspended, bottom, n);
        require(suspended > 25 && bottom > n*.30, "waterfall did not reach receiving tank");
    }

    private static void well(boolean roof) {
        FlipSolver s = new FlipSolver(22, 22, 22, 8000);
        floor(s);
        tank(s, 9, 0, 9, 4, 4, 4);
        if (roof) for (int x=9;x<13;x++) for (int z=9;z<13;z++) s.block(x, 7, z, FULL);
        s.fill(10, 1, 10, 2, 2.6f, 2);
        for (int i = 0; i < 12; ++i) s.step();
        s.burst(11, 2, 11, 22, 5);
        float high = 0;
        int outside = 0;
        for (int t = 0; t < 90; ++t) {
            s.step();
            checkParticles(s);
            int dispersed = 0;
            for (int i = 0; i < s.size(); ++i) {
                float x = s.x(i)-11, z = s.z(i)-11;
                if (x*x+z*z > 6.25) dispersed++;
                high = Math.max(high, s.y(i));
            }
            outside = Math.max(outside, dispersed);
        }
        System.out.printf(Locale.ROOT, "Well: roof=%s, high=%.2f, dispersed=%d%n", roof, high, outside);
        require(high > (roof ? 6.5 : 8.5) && outside > 30, "well pressure impulse failed");
    }

    private static void containment() {
        FlipSolver s = new FlipSolver(6, 8, 6, 600);
        floor(s);
        for (int z = 0; z < 6; z++) for (int y = 1; y < 8; y++) s.block(3, y, z, 0x1249249);
        for (int i = 0; i < 40; ++i) s.add(2, 2+i*.1f, 3, 30, 0, 0);
        for (int i = 0; i < 15; ++i) {
            s.step();
            checkParticles(s);
            for (int j=0; j<s.size(); j++) require(s.x(j) < 3, "thin collider tunnelled");
        }
        int seeded = s.jet(1, 4, 3, 1000, 9);
        require(s.size() == s.capacity && seeded > 0, "particle budget");
        require(s.drain(3,3,3,20) == s.capacity, "bucket drain");
        s.step();
    }

    private static void shallowSheet() {
        FlipSolver s = new FlipSolver(8,6,8,512);
        floor(s);
        for(int i=0;i<12;i++) for(int j=0;j<12;j++) {
            if(i!=5 || j!=5) s.add(2+(i+.5f)/3,1.076f,2+(j+.5f)/3,0,0,0);
        }
        float[] frame=new float[s.size()*6];
        s.snapshot(frame);
        CpuSurface surface=new CpuSurface(s);
        CpuSurface.Mesh mesh=new CpuSurface.Mesh();
        surface.build(frame,s.size(),mesh);
        require(mesh.quads>200,"shallow sheet missing");
        for(int i=0;i<mesh.count*8;i++)
            require(Float.isFinite(mesh.vertices[i]),"non-finite film vertex");
        surface.build(frame,0,mesh);
        require(mesh.quads==0 && mesh.count==0,"drained film");
        for(int i=0;i<frame.length;i+=6){frame[i+1]++; frame[i+4]++;}
        surface.build(frame,s.size(),mesh);
        require(mesh.quads==0,"film without support");
    }

    public static void main(String[] args) {
        shallowSheet();
        containment();
        door();
        glass();
        well(false);
        well(true);
        System.out.println("3-D particle checks passed");
    }
}
