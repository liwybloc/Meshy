package me.lilyorb.meshy.util.network;

import me.lilyorb.meshy.network.MeshPayload;

import java.util.ArrayList;
import java.util.List;

public record MeshBatch(
        long base,
        int sections,
        int offset,
        int total,
        long ticket,
        List<MeshPayload> pieces
) {

    public static final int LIMIT = 256 * 1024;

    public MeshBatch(final long base, final int sections, final int offset, final int total, final boolean ack, final List<MeshPayload> pieces) {
        this(base, sections, offset, total, ack ? 1 : 0, pieces);
    }
    public boolean needsAck() { return ticket != 0; }

    public MeshBatch {
        check(base, sections, offset, total, pieces.size());
        pieces = List.copyOf(pieces);
        final MeshPayload first = pieces.getFirst();
        if (base >= first.revision() || ticket < 0 || base != -1 && ticket != 0) throw new IllegalArgumentException("Invalid delta");
        int size = 32;
        for (final MeshPayload p : pieces) {
            if (p.chunkX() != first.chunkX() || p.chunkZ() != first.chunkZ() || p.revision() != first.revision())
                throw new IllegalArgumentException("Mixed mesh batch");
            size += bound(p);
        }
        if (size > LIMIT) throw new IllegalArgumentException("Oversize mesh batch");
    }

    static void check(final long base, final int sections, final int offset, final int total, final int count) {
        if (base < -1 || sections < 1 || sections > MeshPayload.MAX_SECTIONS || total < sections
                || total > sections * MeshPayload.MAX_PARTS || count < 1 || count > total
                || offset < 0 || offset > total - count) throw new IllegalArgumentException("Invalid mesh batch");
    }


    static int bound(final MeshPayload p) {
        if (p.quads().size() > MeshPayload.MAX_QUADS || p.models().size() > 4096)
            throw new IllegalArgumentException("Oversize part");
        final int biomes = !p.mixedBiomes() ? 0 : p.packed() == null ? 18434 : p.packed().wireBound();
        return 64 + biomes + 20 * p.quads().size() + 25 * p.models().size();
    }


    public MeshBatch explicit() {
        if (surfaceSections() == 0) return this;
        final List<MeshPayload> descriptors = new ArrayList<>(pieces.size());
        for (final MeshPayload p : pieces) {
            descriptors.add(p.seed() == null ? p : new MeshPayload(p.chunkX(), p.chunkZ(), p.sectionY(),
                    p.revision(), p.part(), p.last(), null, p.quads(), p.models(), p.field()));
        }
        return new MeshBatch(base, sections, offset, total, ticket, descriptors);
    }

    public int surfaceSections() {
        int count = 0;
        for (int i = 0; i < pieces.size(); i++) if (surfaceSpan(i) > 0) count++;
        return count;
    }

    int surfaceSpan(final int index) {
        final MeshPayload head = pieces.get(index);
        if (head.seed() == null || head.part() != 0) return 0;
        for (int i = index; i < pieces.size(); i++) {
            final MeshPayload p = pieces.get(i);
            if (p.sectionY() != head.sectionY() || p.part() != i - index
                    || i > index && !p.models().isEmpty()) return 0;
            if (p.last()) return i - index + 1;
        }
        return 0;
    }

    public static List<MeshBatch> split(final long base, final int sections, final boolean ack, final List<MeshPayload> parts) {
        return split(base, sections, ack ? 1L : 0L, parts);
    }
    public static List<MeshBatch> split(final long base, final int sections, final long ticket, final List<MeshPayload> parts) {
        check(base, sections, 0, parts.size(), parts.size());
        final MeshPayload first = parts.getFirst();
        final List<MeshBatch> result = new ArrayList<>();
        for (int start = 0; start < parts.size();) {
            int end = start, size = 32;
            while (end < parts.size()) {
                final MeshPayload current = parts.get(end);
                int next = end+1, bytes = bound(current);
                if (current.seed() != null) {
                    while (next < parts.size() && !parts.get(next-1).last()) bytes += bound(parts.get(next++));
                    if (bytes > LIMIT-32) {
                        next = end+1;
                        bytes = bound(current);
                    }
                }
                if (bytes > LIMIT-size) break;
                size += bytes;
                end = next;
            }
            if (end == start) throw new IllegalArgumentException("Part exceeds packet budget");
            final MeshPayload head = parts.get(start);
            if (head.chunkX() != first.chunkX() || head.chunkZ() != first.chunkZ() || head.revision() != first.revision())
                throw new IllegalArgumentException("Mixed mesh transaction");
            result.add(new MeshBatch(base, sections, start, parts.size(), ticket, parts.subList(start, end)));
            start = end;
        }
        if (result.isEmpty()) throw new IllegalArgumentException("Missing mesh");
        return List.copyOf(result);
    }

}