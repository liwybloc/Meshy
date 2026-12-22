package me.lilyorb.meshy.client;

import java.util.Arrays;
import java.util.List;
import java.util.function.IntPredicate;
import me.lilyorb.meshy.network.MeshPayload.ModelBlock;

public final class FluidIndex {
    private static final FluidIndex EMPTY = new FluidIndex(null, 0, null, 0, 0);
    private final short[] offsets;
    private final int edges;
    private final int range;
    private final int first;
    private final int[] sparse;
    private static final ThreadLocal<Scratch> LOCAL = ThreadLocal.withInitial(Scratch::new);

    private static final class Scratch {
        private final int[] keys = new int[4096];
        private boolean busy;
    }

    private static final int DIRECT_MASK = -1;
    private static final int RANK_MASK = -2;
    private static final int MASK_WORDS = 4096 / Integer.SIZE;
    private static final int SPARSE_LIMIT = 2048;

    private FluidIndex(final short[] offsets, final int edges, final int[] sparse,
                       final int range, final int first) {
        this.range = range;
        this.first = first;
        this.sparse = sparse;
        this.offsets = offsets;
        this.edges = edges;
    }

    public static FluidIndex build(final List<ModelBlock> models, final IntPredicate isFluid) {
        if (models.size() > 4096) throw new IllegalArgumentException("Too many models");
        if (models.isEmpty()) return EMPTY;
        final Scratch shared = LOCAL.get();
        final Scratch scratch = shared.busy ? new Scratch() : shared;
        scratch.busy = true;
        try {
            return collect(models, isFluid, scratch.keys);
        } finally {
            scratch.busy = false;
        }
    }

    private static FluidIndex collect(final List<ModelBlock> models, final IntPredicate isFluid, final int[] keys) {
        boolean ordered = true;
        int count = 0;
        int start = 0;
        int first = 0;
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
            if (count == 0) {
                start = p;
                first = i;
            }
            final int key = p << 12 | i;
            if (count > 0 && (keys[count - 1] >>> 12) >= p) ordered = false;
            keys[count++] = key;
            if ((p & 15) == 0) edges |= 1;
            if ((p & 15) == 15) edges |= 2;
            if ((p & 240) == 0) edges |= 4;
            if ((p & 240) == 240) edges |= 8;
        }
        if (count == 0) return EMPTY;
        if (ordered) {
            final boolean sequential = (keys[count - 1] & 4095) == first + count - 1;
            if (sequential && (keys[count - 1] >>> 12) == start + count - 1)
                return new FluidIndex(null, edges, null, count << 12 | start, first);
            if (sequential && count > MASK_WORDS * 2) {
                final int[] ranked = new int[MASK_WORDS * 2];
                for (int i = 0; i < count; i++) {
                    final int p = keys[i] >>> 12;
                    final int word = p >>> 5;
                    if (ranked[word] == 0) ranked[MASK_WORDS + word] = first + i;
                    ranked[word] |= 1 << p;
                }
                return new FluidIndex(null, edges, ranked, RANK_MASK, 0);
            }
            if (count > MASK_WORDS && aligned(keys, count, first - start)) {
                final int[] mask = new int[MASK_WORDS];
                for (int i = 0; i < count; i++) {
                    final int p = keys[i] >>> 12;
                    mask[p >>> 5] |= 1 << p;
                }
                return new FluidIndex(null, edges, mask, DIRECT_MASK, first - start);
            }
        }
        if (count > SPARSE_LIMIT) {
            final short[] offsets = new short[4096];
            for (int i = 0; i < count; i++) offsets[keys[i] >>> 12] = (short) ((keys[i] & 4095) + 1);
            return new FluidIndex(offsets, edges, null, 0, 0);
        }
        final int[] sparse = Arrays.copyOf(keys, count);
        if (!ordered) Arrays.sort(sparse);
        return new FluidIndex(null, edges, sparse, 0, 0);
    }

    private static boolean aligned(final int[] keys, final int count, final int offset) {
        for (int i = 0; i < count; i++) {
            if ((keys[i] & 4095) != (keys[i] >>> 12) + offset) return false;
        }
        return true;
    }

    public int descriptor(final int position) {
        if ((position & ~4095) != 0) return -1;
        if (offsets != null) return offsets[position] - 1;
        if (sparse == null) {
            final int offset = position - (range & 4095);
            return offset < 0 || offset >= range >>> 12 ? -1 : first + offset;
        }
        if (range < 0) {
            final int word = position >>> 5;
            final int bit = 1 << position;
            final int occupied = sparse[word];
            if ((occupied & bit) == 0) return -1;
            if (range == DIRECT_MASK) return first + position;
            return sparse[word + MASK_WORDS] + Integer.bitCount(occupied & (bit - 1));
        }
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
