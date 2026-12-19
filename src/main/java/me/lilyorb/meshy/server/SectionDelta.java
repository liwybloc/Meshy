package me.lilyorb.meshy.server;

import java.util.*;
import me.lilyorb.meshy.network.MeshPayload;
import me.lilyorb.meshy.server.MeshGeneration.PreparedChunk;

public record SectionDelta(long base, int sections, List<MeshPayload> pieces) {
    public static SectionDelta full(final PreparedChunk next) {
        return new SectionDelta(-1, next.sectionCount(), next.payloads());
    }

    public static SectionDelta between(final PreparedChunk before, final PreparedChunk next) {
        if (before == null || before.revision() >= next.revision() || before.sectionCount() != next.sectionCount())
            return full(next);
        final List<MeshPayload> a = before.payloads(), b = next.payloads();
        List<MeshPayload> changes = null;
        int changed = 0, left = 0, right = 0;
        while (left < a.size() && right < b.size()) {
            final MeshPayload old = a.get(left);
            final MeshPayload fresh = b.get(right);
            if (old.sectionY() != fresh.sectionY() || old.chunkX() != fresh.chunkX() || old.chunkZ() != fresh.chunkZ())
                return full(next);
            final int start = right, prior = left;
            while (!a.get(left++).last()) { }
            while (!b.get(right++).last()) { }
            boolean same = left - prior == right - start;
            for (int k = 0; same && k < right - start; k++) {
                final MeshPayload p = a.get(prior + k);
                final MeshPayload q = b.get(start + k);
                same = Arrays.equals(p.biomeIds(), q.biomeIds()) && p.quads().equals(q.quads())
                        && p.models().equals(q.models());
            }
            if (!same) {
                changed++;
                if (changes == null) changes = new ArrayList<>();
                for (int i = start; i < right; i++) changes.add(b.get(i));
            }
        }
        if (left != a.size() || right != b.size() || changed == next.sectionCount()) return full(next);
        return new SectionDelta(before.revision(), changed, changes == null ? List.of() : List.copyOf(changes));
    }
}
