package me.lilyorb.meshy.mesh;

import java.util.AbstractList;
import java.util.Arrays;
import java.util.List;
import java.util.Objects;
import java.util.RandomAccess;
import me.lilyorb.meshy.network.MeshPayload.Quad;

public final class PackedQuads extends AbstractList<Quad> implements RandomAccess {
    private final int[] words;
    private PackedQuads(final List<Quad> source) {
        words = new int[Math.multiplyExact(4, source.size())];
        int i = 0;
        for (final Quad q : source) {
            final int position = position(q);
            words[i++] = q.stateId();
            words[i++] = position | (q.width()-1) << 15
                    | (q.height()-1) << 19 | q.ambientOcclusion() << 23;
            words[i++] = q.light() | q.biomeId() << 8;
            words[i++] = q.cornerLights();
        }
    }

    private static int position(final Quad q) {
        final int d = q.direction();
        final int plane = (d < 2 ? q.x() : d < 4 ? q.y() : q.z()) - (d & 1);
        final int u = d < 2 ? q.y() : d < 4 ? q.z() : q.x();
        final int v = d < 2 ? q.z() : d < 4 ? q.x() : q.y();
        if (d < 0 || d > 5 || ((plane | u | v | (q.width()-1) | (q.height()-1)) & ~15) != 0
                || (q.ambientOcclusion() & ~255) != 0 || (q.light() & ~255) != 0
                || q.biomeId() < 0 || q.biomeId() > 1_000_000) throw new IllegalArgumentException("Invalid face");
        return d | plane << 3 | u << 7 | v << 11;
    }

    public static List<Quad> forTransport(final List<Quad> quads) {
        if (quads.size() < 4 || quads instanceof PackedQuads || quads instanceof Compact) return quads;
        return new PackedQuads(quads);
    }

    public static List<Quad> pack(final List<Quad> quads) {
        if (quads.size() < 4 || quads instanceof PackedQuads || quads instanceof Compact) return quads;
        final long[] data = GeometryColumns.encode(quads, 2 * quads.size(), PackedQuads::position,
                q -> Integer.toUnsignedLong(q.stateId()) << 20 | q.biomeId(),
                q -> (q.width() - 1) | (q.height() - 1) << 4 | q.ambientOcclusion() << 8,
                q -> Integer.toUnsignedLong(q.cornerLights()) << 8 | q.light());
        return data == null ? new PackedQuads(quads) : new Compact(data, quads.size());
    }

    private static final class Compact extends GeometryColumns<Quad> {
        private Compact(final long[] data, final int count) {
            super(data, count);
        }

        @Override public Quad get(final int index) {
            final int position = position(index);
            final long material = field(0, index);
            final int code = position | (int) field(1, index) << 15;
            final long lighting = field(2, index);
            return unpack((int) (material >>> 20), code, (int) lighting & 255, (int) material & 1048575,
                    (int) (lighting >>> 8));
        }
    }

    @Override public boolean equals(final Object other) {
        if (this == other) return true;
        return other instanceof final PackedQuads packed ? Arrays.equals(words, packed.words) : super.equals(other);
    }

    @Override public int size() { return words.length / 4; }
    @Override public Quad get(final int index) {
        final int i = 4 * Objects.checkIndex(index, size());
        return unpack(words[i], words[i + 1], words[i + 2] & 255, words[i + 2] >>> 8, words[i + 3]);
    }

    private static Quad unpack(final int state, final int code, final int light, final int biome, final int corners) {
        final int d = code & 7;
        final int plane = (code >>> 3 & 15) + (d & 1);
        final int u = code >>> 7 & 15;
        final int v = code >>> 11 & 15;
        return new Quad(state,d,d < 2 ? plane : d < 4 ? v : u,d < 2 ? u : d < 4 ? plane : v,
                d < 2 ? v : d < 4 ? u : plane,1+(code>>>15&15),1+(code>>>19&15),
                light, biome, corners, code >>> 23);
    }
}
