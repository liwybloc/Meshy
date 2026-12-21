package me.lilyorb.meshy.mesh;

import java.util.List;
import me.lilyorb.meshy.network.MeshPayload.ModelBlock;

public final class ModelNeighborhood {
    public static final int BYTES = GreedyMesher.INPUT_SIZE / 8;
    private static final int[] OFFSETS = offsets();

    private ModelNeighborhood() {}

    private static int[] offsets() {
        final int[] result = new int[20];
        final int[] stride = {1,324,18};
        for (int octant = 0; octant < 8; octant++) {
            for (int axis = 0; axis < 3; axis++) {
                final int u = (axis + 1) % 3, v = (axis + 2) % 3;
                final int du = octant >>> u & 1, dv = octant >>> v & 1;
                result[4 * axis + du + 2 * dv] = (2 * du - 1) * stride[u] + (2 * dv - 1) * stride[v];
                result[12 + octant] += ((octant >>> axis & 1) * 2 - 1) * stride[axis];
            }
        }
        return result;
    }

    private static int center(final int pos) {
        return GreedyMesher.index(pos & 15, pos >>> 8, pos >>> 4 & 15);
    }

    public static int predict(final int[] halo, final int pos) {
        final int origin = center(pos);
        int value = 0;
        for (int i = 0; i < OFFSETS.length; i++) {
            final int neighbor = halo[origin + OFFSETS[i]];
            value |= ((neighbor | -neighbor) >>> 31) << i;
        }
        return value;
    }

    public static int mask(final byte[] grid, final int pos) {
        final int origin = center(pos);
        int value = 0;
        for (int i = 0; i < OFFSETS.length; i++) {
            final int at = origin + OFFSETS[i];
            value |= (grid[at >>> 3] >>> (at & 7) & 1) << i;
        }
        return value;
    }

    public static byte[] encode(final List<ModelBlock> models, final int[] masks) {
        if (masks == null || masks.length < 128) return null;
        int count = 0;
        for (final int mask : masks) {
            if (mask < 0) return null;
            if (mask != 0) count++;
        }
        if (count < 128) return null;
        final byte[] grid = new byte[BYTES];
        for (int i = 0; i < masks.length; i++) {
            final int origin = center(models.get(i).position());
            for (int bits = masks[i]; bits != 0; bits &= bits - 1) {
                final int at = origin + OFFSETS[Integer.numberOfTrailingZeros(bits)];
                grid[at >>> 3] |= (byte) (1 << (at & 7));
            }
        }
        for (int i = 0; i < masks.length; i++) {
            if (mask(grid, models.get(i).position()) != masks[i]) return null;
        }
        return grid;
    }
}
