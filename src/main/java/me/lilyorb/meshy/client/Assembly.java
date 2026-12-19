package me.lilyorb.meshy.client;

import java.util.*;
import me.lilyorb.meshy.network.*;

/** One ordered chunk transaction. Never publish intermediate section data. */
public final class Assembly {
    private final int x, z, minY, maxY, count, total;
    private final long revision, base;
    private final long ticket;
    private final List<MeshPayload> parts = new ArrayList<>();
    private int complete, nextPart, area, models;
    private long nextY;
    private final long started = System.nanoTime();

    public Assembly(MeshBatchPayload first, int minY, int maxY, long installed) {
        MeshPayload p = first.pieces().getFirst();
        x = p.chunkX();
        z = p.chunkZ();
        revision = p.revision();
        base = first.base();
        this.minY = minY;
        this.maxY = maxY;
        nextY = minY;
        count = first.sections();
        total = first.total();
        ticket = first.ticket();
        long height = (long) maxY - minY + 1;
        if (first.offset() != 0 || base != -1 && base != installed || revision < installed
                || count > height || base == -1 && count != height)
            throw new IllegalArgumentException("Missing or stale mesh base");
    }

    public boolean add(MeshBatchPayload packet) {
        if (packet.offset() != parts.size() || packet.sections() != count || packet.total() != total
                || packet.base() != base || packet.ticket() != ticket)
            throw new IllegalArgumentException("Discontinuous mesh transaction");
        for (MeshPayload p : packet.pieces()) {
            if (p.chunkX() != x || p.chunkZ() != z || p.revision() != revision
                    || p.sectionY() < minY || p.sectionY() > maxY || p.sectionY() < nextY
                    || (nextPart != 0 || base == -1) && p.sectionY() != nextY
                    || p.part() != nextPart || (nextPart == 0) != (p.biomeIds() != null))
                throw new IllegalArgumentException("Discontinuous section");
            nextY = p.sectionY();
            for (var q : p.quads()) area += q.width() * q.height();
            models += p.models().size();
            if (area > 3 * 17 * 256 || models > 4096) throw new IllegalArgumentException("Oversize section");
            parts.add(p);
            if (p.last()) {
                nextY++;
                complete++;
                nextPart = area = models = 0;
            } else nextPart++;
        }
        if (complete > count || (complete == count) != (parts.size() == total)
                || parts.size() == total && nextPart != 0)
            throw new IllegalArgumentException("Inconsistent mesh manifest");
        return complete == count;
    }

    public record Section(int y, int[] biomes, List<MeshPayload.Quad> quads, List<MeshPayload.ModelBlock> models) {}

    public static List<Section> merge(List<MeshPayload> ordered) {
        List<Section> result = new ArrayList<>();
        for (int i = 0; i < ordered.size();) {
            MeshPayload first = ordered.get(i++);
            if (first.part() != 0 || first.biomeIds() == null) throw new IllegalArgumentException("Missing section head");
            if (first.last()) {
                result.add(new Section(first.sectionY(), first.biomeIds(), first.quads(), first.models()));
                continue;
            }
            var quads = new ArrayList<>(first.quads());
            var models = new ArrayList<>(first.models());
            MeshPayload last = first;
            while (!last.last()) {
                if (i == ordered.size()) throw new IllegalArgumentException("Missing final part");
                MeshPayload p = ordered.get(i++);
                if (p.sectionY() != first.sectionY() || p.part() != last.part() + 1)
                    throw new IllegalArgumentException("Out of order");
                quads.addAll(p.quads());
                models.addAll(p.models());
                last = p;
            }
            result.add(new Section(first.sectionY(), first.biomeIds(), List.copyOf(quads), List.copyOf(models)));
        }
        return result;
    }

    public List<Section> finish() {
        if (complete != count || parts.size() != total) throw new IllegalStateException("Incomplete mesh");
        return merge(parts);
    }

    public long revision() { return revision; }
    public long started() { return started; }
}
