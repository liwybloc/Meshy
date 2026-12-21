package me.lilyorb.meshy.server;

import java.util.*;
import java.lang.ref.WeakReference;
import me.lilyorb.meshy.network.MeshPayload;
import me.lilyorb.meshy.server.MeshGeneration.PreparedChunk;

public record SectionDelta(long base, int sections, List<MeshPayload> pieces) {
    public static final class Base extends WeakReference<PreparedChunk> {
        private final long wireRevision;
        private final MeshGeneration.SectionHashes hashes;
        private final int x, z, minY, height;
        private final int biome;
        private final long empty;

        public Base(final PreparedChunk chunk) {
            this(chunk, chunk.revision());
        }

        private Base(final PreparedChunk chunk, final long wireRevision) {
            super(chunk);
            this.wireRevision = wireRevision;
            hashes = chunk.hashes();
            final MeshPayload first = chunk.payloads().getFirst();
            x = first.chunkX();
            z = first.chunkZ();
            minY = first.sectionY();
            height = chunk.sectionCount();
            int id = -1;
            long mask = 0;
            for (final MeshPayload part : chunk.payloads()) {
                if (!uniformEmpty(part)) continue;
                final int index = part.sectionY() - minY;
                if (index < 0 || index >= height) continue;
                final int value = part.uniformBiome();
                if (id == -1) id = value;
                if (id == value) mask |= 1L << index;
            }
            biome = id;
            empty = mask;
        }

        private static boolean uniformEmpty(final MeshPayload part) {
            return part.part() == 0 && part.last() && part.quads().isEmpty() && part.models().isEmpty()
                    && part.hasBiomes() && !part.mixedBiomes();
        }

        private SectionDelta compareHashes(final PreparedChunk next) {
            final List<MeshPayload> parts = next.payloads();
            List<MeshPayload> changed = null;
            int cursor = 0, sections = 0;
            for (int i = 0; i < height; i++) {
                final int start = cursor;
                boolean last = false;
                while (!last) {
                    if (cursor == parts.size()) return full(next);
                    final MeshPayload part = parts.get(cursor);
                    if (part.chunkX() != x || part.chunkZ() != z || part.sectionY() != minY + i
                            || part.part() != cursor - start) return full(next);
                    last = part.last();
                    cursor++;
                }
                if (hashes.same(next.hashes(), i)) continue;
                if (changed == null) changed = new ArrayList<>();
                sections++;
                for (int j = start; j < cursor; j++) changed.add(parts.get(j));
            }
            if (cursor != parts.size() || sections == height) return full(next);
            return new SectionDelta(wireRevision, sections, changed == null ? List.of() : List.copyOf(changed));
        }

        public SectionDelta changes(final PreparedChunk next) {
            if (next.revision() <= wireRevision || next.sectionCount() != height) return full(next);
            final PreparedChunk previous = get();
            if (previous != null) {
                final SectionDelta delta = between(previous, next);
                return delta.base() == -1 || delta.base() == wireRevision ? delta
                        : new SectionDelta(wireRevision, delta.sections(), delta.pieces());
            }
            if (hashes != null && next.hashes() != null) return compareHashes(next);
            if (empty == 0) return full(next);
            final List<MeshPayload> changes = new ArrayList<>();
            int skipped = 0;
            for (final MeshPayload part : next.payloads()) {
                final int index = part.sectionY() - minY;
                if (part.chunkX() != x || part.chunkZ() != z || index < 0 || index >= height) return full(next);
                if ((empty & 1L << index) != 0 && uniformEmpty(part) && part.uniformBiome() == biome) {
                    skipped++;
                    continue;
                }
                changes.add(part);
            }
            if (skipped == 0) return full(next);
            return new SectionDelta(wireRevision, height - skipped, List.copyOf(changes));
        }
    }

    public Base sent(final PreparedChunk next) {
        return new Base(next, sections == 0 ? base : next.revision());
    }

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
                same = p.sameBiomes(q) && p.quads().equals(q.quads())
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
