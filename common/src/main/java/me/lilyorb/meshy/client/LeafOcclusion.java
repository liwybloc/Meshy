package me.lilyorb.meshy.client;

import java.util.List;
import java.util.function.IntPredicate;
import me.lilyorb.meshy.network.MeshPayload.ModelBlock;

/** Client-side foliage samples missing from the solid mesh's occupancy halo. */
public final class LeafOcclusion {
    private LeafOcclusion() {}

    public static final class Mask {
        public static final Mask EMPTY = new Mask(null);
        private final long[] words;

        private Mask(final long[] words) { this.words = words; }

        public static Mask build(final List<ModelBlock> models, final IntPredicate isLeaf) {
            long[] words = null;
            int last = -1;
            boolean leaf = false;
            for (final var model : models) {
                if (model.stateId() != last) {
                    last = model.stateId();
                    leaf = isLeaf.test(last);
                }
                if (!leaf) continue;
                if (words == null) words = new long[64];
                final int p = model.position();
                words[p >>> 6] |= 1L << (p & 63);
            }
            return words == null ? EMPTY : new Mask(words);
        }

        public boolean contains(final int x, final int y, final int z) {
            if (words == null) return false;
            final int p = (y & 15) << 8 | (z & 15) << 4 | (x & 15);
            return (words[p >>> 6] & 1L << (p & 63)) != 0;
        }

        public boolean boundaryChanged(final Mask other) {
            if (this == other) return false;
            for (int i = 0; i < 64; i++) {
                final long diff = (words == null ? 0 : words[i]) ^ (other.words == null ? 0 : other.words[i]);
                if (diff == 0) continue;
                if (i < 4 || i >= 60 || (diff & 0x8001800180018001L) != 0
                        || (i % 4 == 0 && (diff & 0xffffL) != 0)
                        || (i % 4 == 3 && (diff >>> 48) != 0)) return true;
            }
            return false;
        }
    }

    @FunctionalInterface public interface Sample { boolean at(int x, int y, int z); }
    @FunctionalInterface public interface Sections { Mask get(int dx, int dy, int dz); }

    /** Resolve each neighboring section once per build. Null selects its native clone. */
    public static final class Neighborhood implements Sample {
        private final Mask[] masks = new Mask[27];
        private long[] solids;
        private int resolved = 1 << 13;
        private final Sections sections;
        private final Sample nativeLeaves;

        public Neighborhood(final Mask center, final Sections sections, final Sample nativeLeaves) {
            masks[13] = center;
            this.sections = sections;
            this.nativeLeaves = nativeLeaves;
        }

        public void solid(final int x, final int y, final int z) {
            if (masks[13] == Mask.EMPTY) return;
            if (solids == null) solids = new long[64];
            final int p = y << 8 | z << 4 | x;
            solids[p >>> 6] |= 1L << (p & 63);
        }

        public boolean hidden(final int x, final int y, final int z, final boolean opaqueLeaves) {
            if (opaqueLeaves && at(x, y, z)) return true;
            if (solids == null || ((x | y | z) & ~15) != 0) return false;
            final int p = y << 8 | z << 4 | x;
            return (solids[p >>> 6] & 1L << (p & 63)) != 0;
        }

        public int contribution(final int x, final int y, final int z, final int direction, final boolean model) {
            if (masks[13] == Mask.EMPTY && x > 0 && x < 15 && y > 0 && y < 15 && z > 0 && z < 15) return 0;
            return extra(this, x, y, z, direction, model);
        }

        @Override public boolean at(final int x, final int y, final int z) {
            if (((x | y | z) & ~15) == 0) return masks[13].contains(x, y, z);
            final int dx = x >> 4, dy = y >> 4, dz = z >> 4;
            final int i = 13 + dx + dz * 3 + dy * 9;
            if ((resolved & 1 << i) == 0) {
                masks[i] = sections.get(dx, dy, dz);
                resolved |= 1 << i;
            }
            return masks[i] == null ? nativeLeaves.at(x,y,z) : masks[i].contains(x,y,z);
        }
    }

    public static int extra(final Sample leaves, final int x, final int y, final int z,
                            final int direction, final boolean model) {
        final int axis = direction / 2, sign = (direction & 1) == 0 ? -1 : 1;
        final int bx = x + (axis == 0 ? sign : 0);
        final int by = y + (axis == 1 ? sign : 0);
        final int bz = z + (axis == 2 ? sign : 0);
        final int center = leaves.at(bx, by, bz) ? 0x1111 : 0;
        if (model) return center;
        int result = center;
        for (int du = -1; du <= 1; du++) for (int dv = -1; dv <= 1; dv++) {
            if (du == 0 && dv == 0) continue;
            final int dx = axis == 0 ? 0 : axis == 1 ? dv : du;
            final int dy = axis == 1 ? 0 : axis == 2 ? dv : du;
            final int dz = axis == 2 ? 0 : axis == 0 ? dv : du;
            if (leaves.at(bx + dx, by + dy, bz + dz)) {
                final int u = du < 0 ? 0x0011 : du > 0 ? 0x1100 : 0x1111;
                final int v = dv < 0 ? 0x1001 : dv > 0 ? 0x0110 : 0x1111;
                result += u & v;
            }
        }
        return result;
    }

    public static float blend(final int extra, final float u, final float v) {
        return (extra & 15) * (1-u) * (1-v) + (extra >>> 4 & 15) * (1-u) * v
                + (extra >>> 8 & 15) * u * v + (extra >>> 12 & 15) * u * (1-v);
    }
}
