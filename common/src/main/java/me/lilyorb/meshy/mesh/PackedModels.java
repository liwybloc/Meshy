package me.lilyorb.meshy.mesh;

import java.util.AbstractList;
import java.util.Arrays;
import java.util.List;
import java.util.Objects;
import java.util.RandomAccess;
import me.lilyorb.meshy.network.MeshPayload.ModelBlock;

public final class PackedModels extends AbstractList<ModelBlock> implements RandomAccess {
    private final long[] words;

    private PackedModels(final List<ModelBlock> source) {
        words = new long[Math.multiplyExact(3, source.size())];
        int i = 0;
        for (final ModelBlock m : source) {
            position(m);
            words[i++] = (long) m.stateId() << 32 | (long) m.biomeId() << 12 | m.position();
            words[i++] = (long) m.fluidHeights() << 32 | m.fluidFaces();
            words[i++] = m.faceAo() << 16 | m.fluidLight() << 8 | m.light();
        }
    }

    private static int position(final ModelBlock m) {
        if ((m.position() & ~4095) != 0 || (m.biomeId() & ~1048575) != 0
                || (m.fluidFaces() & ~63) != 0 || ((m.light() | m.fluidLight()) & ~255) != 0
                || m.faceAo() >>> 48 != 0) throw new IllegalArgumentException("Invalid model");
        return m.position();
    }

    public static List<ModelBlock> forTransport(final List<ModelBlock> models) {
        if (models.size() < 4 || models instanceof PackedModels || models instanceof Compact) return models;
        return new PackedModels(models);
    }

    public static List<ModelBlock> pack(final List<ModelBlock> models) {
        if (models.size() < 4 || models instanceof PackedModels || models instanceof Compact) return models;
        final long[] data = GeometryColumns.encode(models, 3 * models.size(), PackedModels::position,
                m -> Integer.toUnsignedLong(m.stateId()) << 20 | m.biomeId(),
                m -> Integer.toUnsignedLong(m.fluidHeights()) << 22 | m.fluidFaces() << 16
                        | m.fluidLight() << 8 | m.light(),
                ModelBlock::faceAo);
        return data == null ? new PackedModels(models) : new Compact(data, models.size());
    }

    public static long stateAndLight(final List<ModelBlock> models, final int index) {
        Objects.checkIndex(index, models.size());
        if (models instanceof final Compact compact)
            return compact.field(0, index) >>> 20 << 8 | (compact.field(1, index) & 255);
        if (models instanceof final PackedModels fixed)
            return fixed.words[3 * index] >>> 32 << 8 | (fixed.words[3 * index + 2] & 255);
        final ModelBlock model = models.get(index);
        return Integer.toUnsignedLong(model.stateId()) << 8 | model.light();
    }

    private static final class Compact extends GeometryColumns<ModelBlock> {
        private Compact(final long[] data, final int count) {
            super(data, count);
        }

        @Override public ModelBlock get(final int index) {
            final int position = position(index);
            final long material = field(0, index);
            final long fluid = field(1, index);
            return new ModelBlock(position, (int) (material >>> 20), (int) fluid & 255, (int) material & 1048575,
                    (int) (fluid >>> 16) & 63, (int) (fluid >>> 22), field(2, index), (int) (fluid >>> 8) & 255);
        }
    }

    @Override public boolean equals(final Object other) {
        if (this == other) return true;
        return other instanceof final PackedModels packed ? Arrays.equals(words, packed.words) : super.equals(other);
    }

    @Override public int size() { return words.length / 3; }

    @Override public ModelBlock get(final int index) {
        final int i = 3 * Objects.checkIndex(index, size());
        final long block = words[i];
        final long fluid = words[i + 1];
        final long light = words[i + 2];
        return new ModelBlock((int) block & 4095, (int) (block >>> 32), (int) light & 255,
                (int) block >>> 12, (int) fluid, (int) (fluid >>> 32), light >>> 16, (int) (light >>> 8) & 255);
    }
}
