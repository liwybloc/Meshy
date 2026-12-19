package me.lilyorb.meshy.client;

import java.util.List;
import java.util.function.IntPredicate;
import me.lilyorb.meshy.network.MeshPayload.ModelBlock;

public final class FluidIndex {
    private static final FluidIndex EMPTY = new FluidIndex(null, 0, false);
    private final short[] offsets;
    private final int edges;
    private final boolean sparse;
    private static final int SPARSE_LIMIT = 48;

    private FluidIndex(final short[] offsets, final int edges, final boolean sparse) {
        this.sparse = sparse;
        this.offsets = offsets;
        this.edges = edges;
    }

    public static FluidIndex build(final List<ModelBlock> models, final IntPredicate isFluid) {
        if (models.size() > 4096) throw new IllegalArgumentException("Too many models");
        short[] offsets = null;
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
            final boolean small = models.size() <= SPARSE_LIMIT;
            if (offsets == null) offsets = new short[small ? models.size() * 2 : 4096];
            final int p = m.position();
            if ((p & ~4095) != 0) throw new IllegalArgumentException("Invalid fluid position");
            if (small) {
                offsets[i * 2] = (short) p;
                offsets[i * 2 + 1] = (short) (i + 1);
            } else offsets[p] = (short) (i + 1);
            if ((p & 15) == 0) edges |= 1;
            if ((p & 15) == 15) edges |= 2;
            if ((p & 240) == 0) edges |= 4;
            if ((p & 240) == 240) edges |= 8;
        }
        return offsets == null ? EMPTY : new FluidIndex(offsets, edges, models.size() <= SPARSE_LIMIT);
    }

    public int descriptor(final int position) {
        if (offsets == null || (position & ~4095) != 0) return -1;
        if (!sparse) return offsets[position] - 1;
        for (int i = offsets.length - 2; i >= 0; i -= 2)
            if (offsets[i] == position && offsets[i + 1] != 0) return offsets[i + 1] - 1;
        return -1;
    }
    public int edges() { return edges; }
    public int arrayBytes() { return offsets == null ? 0 : offsets.length * Short.BYTES; }
}
