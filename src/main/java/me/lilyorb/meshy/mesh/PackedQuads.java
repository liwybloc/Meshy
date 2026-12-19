package me.lilyorb.meshy.mesh;

import java.util.AbstractList;
import java.util.List;
import java.util.Objects;
import java.util.RandomAccess;
import me.lilyorb.meshy.network.MeshPayload.Quad;

/** Immutable client storage for validated descriptors. Materialize only on a section rebuild. */
public final class PackedQuads extends AbstractList<Quad> implements RandomAccess {
    private final int[] words;
    private PackedQuads(List<Quad> source) {
        words = new int[Math.multiplyExact(4, source.size())];
        int i = 0;
        for (Quad q : source) {
            int d = q.direction();
            int plane = (d < 2 ? q.x() : d < 4 ? q.y() : q.z()) - (d & 1);
            int u = d < 2 ? q.y() : d < 4 ? q.z() : q.x();
            int v = d < 2 ? q.z() : d < 4 ? q.x() : q.y();
            if (d < 0 || d > 5 || ((plane | u | v | (q.width()-1) | (q.height()-1)) & ~15) != 0
                    || (q.ambientOcclusion() & ~255) != 0 || (q.light() & ~255) != 0
                    || q.biomeId() < 0 || q.biomeId() > 1_000_000) throw new IllegalArgumentException("Invalid face");
            words[i++] = q.stateId();
            words[i++] = d | plane << 3 | u << 7 | v << 11 | (q.width()-1) << 15
                    | (q.height()-1) << 19 | q.ambientOcclusion() << 23;
            words[i++] = q.light() | q.biomeId() << 8;
            words[i++] = q.cornerLights();
        }
    }

    public static List<Quad> pack(List<Quad> quads) {
        return quads.size() < 64 || quads instanceof PackedQuads ? quads : new PackedQuads(quads);
    }

    @Override public int size() { return words.length / 4; }
    @Override public Quad get(int index) {
        int i = 4 * Objects.checkIndex(index, size());
        int code = words[i+1], d = code & 7, plane = (code >>> 3 & 15) + (d & 1);
        int u = code >>> 7 & 15, v = code >>> 11 & 15;
        return new Quad(words[i],d,d < 2 ? plane : d < 4 ? v : u,d < 2 ? u : d < 4 ? plane : v,
                d < 2 ? v : d < 4 ? u : plane,1+(code>>>15&15),1+(code>>>19&15),
                words[i+2]&255,words[i+2]>>>8,words[i+3],code>>>23);
    }
}
