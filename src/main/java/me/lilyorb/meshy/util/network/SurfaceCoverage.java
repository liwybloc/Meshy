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

    private static final int[] STEP = {1, 324, 18};

    static byte[] coverage(final int[] halo) {
        final byte[] mask = new byte[N / 8];
        for (int cell = 0; cell < 4096; cell++) {
            final int at = index(cell);
            if (halo[at] == 0 || notExposed(halo, at)) continue;
            for (int axis = 0; axis < 3; axis++) {
                final int u = STEP[(axis + 1) % 3], v = STEP[(axis + 2) % 3];
                for (int sign = -1; sign <= 1; sign += 2) {
                    final int outside = at + sign * STEP[axis];
                    if (halo[outside] != 0) continue;
                    for (int a = -1; a <= 1; a++) for (int b = -1; b <= 1; b++) {
                        final int i = outside + a * u + b * v;
                        if (halo[i] != 0) continue;
                        final int x = i % 18, z = i / 18 % 18;
                        if ((x == 0 || x == 17) && (z == 0 || z == 17)) continue;
                        mask[i >>> 3] |= (byte) (1 << (i & 7));
                    }
                }
            }
        }
        return mask;
    }
}
