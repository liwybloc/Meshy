package me.lilyorb.meshy.util.network;

import me.lilyorb.meshy.mesh.GreedyMesher;

final class SurfaceCoverage {
    private SurfaceCoverage() {}

    private static final int N = GreedyMesher.INPUT_SIZE;
    static boolean notExposed(final int[] halo, final int at) {
        return halo[at - 1] != 0 && halo[at + 1] != 0 && halo[at - 18] != 0 && halo[at + 18] != 0
                && halo[at - 324] != 0 && halo[at + 324] != 0;
    }

    static int index(final int cell) {
        return GreedyMesher.index(cell & 15, cell >>> 8, cell >>> 4 & 15);
    }

    private static final int INTERIOR = 0x1fffe;
    private static final ThreadLocal<Rows> ROWS = ThreadLocal.withInitial(Rows::new);

    private static final class Rows {
        private final int[] occupied = new int[324];
        private final int[] sampled = new int[324];

        private void mark(final int index, final int step, final int source) {
            final int empty = source & ~occupied[index];
            if (empty == 0) return;
            final int span = empty | (empty << 1) | (empty >>> 1);
            sampled[index - step] |= span;
            sampled[index] |= span;
            sampled[index + step] |= span;
        }
    }

    static byte[] coverage(final int[] halo) {
        final Rows rows = ROWS.get();
        final int[] occupied = rows.occupied;
        final int[] sampled = rows.sampled;
        for (int i = 0; i < occupied.length; i++) {
            int cells = 0;
            for (int x = 0; x < 18; x++) cells |= (halo[i * 18 + x] > 0 ? 1 : 0) << x;
            occupied[i] = cells;
            sampled[i] = 0;
        }
        for (int y = 1; y <= 16; y++) for (int z = 1; z <= 16; z++) {
            final int i = y * 18 + z;
            final int center = occupied[i] & INTERIOR;
            if (center == 0) continue;
            rows.mark(i - 18, 1, center);
            rows.mark(i + 18, 1, center);
            rows.mark(i - 1, 18, center);
            rows.mark(i + 1, 18, center);
            final int sides = ((center << 1) | (center >>> 1)) & ~occupied[i];
            if (sides == 0) continue;
            for (int j = i - 18; j <= i + 18; j += 18) {
                sampled[j - 1] |= sides;
                sampled[j] |= sides;
                sampled[j + 1] |= sides;
            }
        }

        final byte[] mask = new byte[N / 8];
        for (int i = 0; i < sampled.length; i++) {
            final int z = i % 18;
            final int valid = z == 0 || z == 17 ? INTERIOR : 0x3ffff;
            final int cells = (sampled[i] & valid & ~occupied[i]) << ((i * 18) & 7);
            final int offset = i * 18 >>> 3;
            mask[offset] |= (byte) cells;
            mask[offset + 1] = (byte) (cells >>> 8);
            mask[offset + 2] = (byte) (cells >>> 16);
        }
        return mask;
    }
}
