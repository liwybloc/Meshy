package me.lilyorb.meshy.server;

import java.util.*;
import me.lilyorb.meshy.network.MeshPayload;
import me.lilyorb.meshy.server.MeshGeneration.PreparedChunk;

/** Compare consecutive immutable generations without trusting 32-bit collection hashes. */
public record SectionDelta(long base, int sections, List<MeshPayload> pieces) {
    public static SectionDelta full(PreparedChunk next) {
        return new SectionDelta(-1, next.sectionCount(), next.payloads());
    }

    public static SectionDelta between(PreparedChunk before, PreparedChunk next) {
        if (before == null || before.revision() >= next.revision() || before.sectionCount() != next.sectionCount())
            return full(next);
        List<MeshPayload> a = before.payloads(), b = next.payloads();
        List<MeshPayload> changes = new ArrayList<>();
        int changed = 0, left = 0, right = 0;
        while (left < a.size() && right < b.size()) {
            MeshPayload old = a.get(left), fresh = b.get(right);
            if (old.sectionY() != fresh.sectionY() || old.chunkX() != fresh.chunkX() || old.chunkZ() != fresh.chunkZ())
                return full(next);
            int start = right, prior = left;
            while (!a.get(left++).last()) { }
            while (!b.get(right++).last()) { }
            boolean same = left - prior == right - start;
            for (int k = 0; same && k < right - start; k++) {
                MeshPayload p = a.get(prior + k), q = b.get(start + k);
                same = Arrays.equals(p.biomeIds(), q.biomeIds()) && p.quads().equals(q.quads())
                        && p.models().equals(q.models());
            }
            if (!same) {
                changed++;
                changes.addAll(b.subList(start, right));
            }
        }
        if (left != a.size() || right != b.size() || changed == next.sectionCount()) return full(next);
        return new SectionDelta(before.revision(), changed, List.copyOf(changes));
    }
}
