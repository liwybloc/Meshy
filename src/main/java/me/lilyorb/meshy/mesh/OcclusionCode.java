package me.lilyorb.meshy.mesh;

public final class OcclusionCode {
    private OcclusionCode() {}
    private static final long[] CONTRIBUTIONS = contributions();

    private static int shift(final int octant, final int axis) {
        final int side = (octant >>> axis) & 1;
        final int u = octant >>> ((axis+1)%3) & 1;
        final int v = octant >>> ((axis+2)%3) & 1;
        return 8 * (2*axis + side) + 2 * (u == 0 ? v : 3-v);
    }

    private static int edge(final int octant, final int axis) {
        return 4*axis + (octant >>> ((axis+1)%3) & 1) + 2*(octant >>> ((axis+2)%3) & 1);
    }

    private static long[] contributions() {
        final long[] data = new long[20];
        for (int i=0; i<8; i++) for (int axis=0; axis<3; axis++) {
            final long bit = 1L << shift(i,axis);
            data[12+i] |= bit;
            data[edge(i,(axis+1)%3)] |= bit;
            data[edge(i,(axis+2)%3)] |= bit;
        }
        return data;
    }

    public static long unpack(int mask) {
        if ((mask >>> 20) != 0) throw new IllegalArgumentException("Invalid AO mask");
        long ao = 0;
        while (mask != 0) {
            ao += CONTRIBUTIONS[Integer.numberOfTrailingZeros(mask)];
            mask &= mask-1;
        }
        return ao;
    }

    public static int pack(final long ao) {
        int mask = 0;
        for (int i=0; i<8; i++) {
            final int x = (int)(ao >>> shift(i,0)) & 3;
            final int y = (int)(ao >>> shift(i,1)) & 3;
            final int z = (int)(ao >>> shift(i,2)) & 3;
            final int sum = x+y+z;
            final int total = sum >>> 1;
            mask |= (sum & 1) << (12+i);
            if (total > x) mask |= 1 << edge(i,0);
            if (total > y) mask |= 1 << edge(i,1);
            if (total > z) mask |= 1 << edge(i,2);
        }
        return unpack(mask) == ao ? mask : -1;
    }
}
