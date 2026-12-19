package me.lilyorb.meshy.client;

import java.util.Arrays;
import java.util.List;
import java.util.function.IntPredicate;
import me.lilyorb.meshy.network.MeshPayload.ModelBlock;

public final class FluidIndex {
    private static final FluidIndex EMPTY = new FluidIndex(null, 0, null);
    private final short[] offsets;
    private final int edges;
    private final int[] sparse;
    private static final int SPARSE_LIMIT = 2048;

    private FluidIndex(final short[] offsets, final int edges, final int[] sparse) {
        this.sparse = sparse;
        this.offsets = offsets;
        this.edges = edges;
    }

    public static FluidIndex build(final List<ModelBlock> models, final IntPredicate isFluid) {
        if (models.size() > 4096) throw new IllegalArgumentException("Too many models");
        short[] offsets = null;
        int[] sparse = null;
        int count = 0;
        int edges = 0;
        int previous = 0;
        boolean fluid = false;
        for (int i = 0; i < models.size(); i++) {
            final ModelBlock m = models.get(i);
            if (i == 0 || m.stateId() != previous) {
                previous = m.stateId();
                fluid = isFluid.test(previous);
            }
            if (!fluid) continue;
            final int p = m.position();
            if ((p & ~4095) != 0) throw new IllegalArgumentException("Invalid fluid position");
            if (count == SPARSE_LIMIT) {
                offsets = new short[4096];
                for (final int key : sparse) offsets[key >>> 12] = (short) ((key & 4095) + 1);
                sparse = null;
            }
            if (offsets != null) offsets[p] = (short) (i + 1);
            else {
                if (sparse == null) sparse = new int[Math.min(16, models.size())];
                if (count == sparse.length) sparse = Arrays.copyOf(sparse, Math.min(SPARSE_LIMIT, count * 2));
                sparse[count] = p << 12 | i;
            }
            count++;
            if ((p & 15) == 0) edges |= 1;
            if ((p & 15) == 15) edges |= 2;
            if ((p & 240) == 0) edges |= 4;
            if ((p & 240) == 240) edges |= 8;
        }
        if (count == 0) return EMPTY;
        if (offsets != null) return new FluidIndex(offsets, edges, null);
        if (sparse.length != count) sparse = Arrays.copyOf(sparse, count);
        Arrays.sort(sparse);
        return new FluidIndex(null, edges, sparse);
    }

    public int descriptor(final int position) {
        if ((position & ~4095) != 0) return -1;
        if (offsets != null) return offsets[position] - 1;
        if (sparse == null) return -1;
        final int limit = (position + 1) << 12;
        int lo = 0;
        int hi = sparse.length;
        while (lo < hi) {
            final int mid = (lo + hi) >>> 1;
            if (sparse[mid] < limit) lo = mid + 1;
            else hi = mid;
        }
        return lo > 0 && sparse[lo - 1] >>> 12 == position ? sparse[lo - 1] & 4095 : -1;
    }
    public int edges() { return edges; }
    public int arrayBytes() {
        if (sparse != null) return sparse.length * Integer.BYTES;
        return offsets == null ? 0 : offsets.length * Short.BYTES;
    }
}
