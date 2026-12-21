package me.lilyorb.meshy.client;

import me.lilyorb.meshy.util.network.MeshBatch;
import java.util.*;
import me.lilyorb.meshy.mesh.PackedBiomes;
import me.lilyorb.meshy.network.*;

public final class Assembly {
    private final int x, z, minY, maxY, count, total;
    private final long revision, base;
    private final long ticket;
    private final List<MeshPayload> parts;
    private int complete, nextPart, area, models;
    private long nextY;
    private final long started = System.nanoTime();

    public Assembly(final MeshBatch first, final int minY, final int maxY, final long installed) {
        final MeshPayload p = first.pieces().getFirst();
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
        final long height = (long) maxY - minY + 1;
        if (first.offset() != 0 || base != -1 && base != installed || revision < installed
                || count > height || base == -1 && count != height)
            throw new IllegalArgumentException("Missing or stale mesh base");
        parts = new ArrayList<>(total);
    }

    public boolean add(final MeshBatch packet) {
        final int size = parts.size(), completed = complete, part = nextPart;
        final int oldArea = area, oldModels = models;
        final long y = nextY;
        try {
            return append(packet);
        } catch (final IllegalArgumentException failure) {
            parts.subList(size, parts.size()).clear();
            complete = completed;
            nextPart = part;
            area = oldArea;
            models = oldModels;
            nextY = y;
            throw failure;
        }
    }

    private boolean append(final MeshBatch packet) {
        if (packet.offset() != parts.size() || packet.sections() != count || packet.total() != total
                || packet.base() != base || packet.ticket() != ticket)
            throw new IllegalArgumentException("Discontinuous mesh transaction");
        for (final MeshPayload p : packet.pieces()) {
            if (p.chunkX() != x || p.chunkZ() != z || p.revision() != revision
                    || p.sectionY() < minY || p.sectionY() > maxY || p.sectionY() < nextY
                    || (nextPart != 0 || base == -1) && p.sectionY() != nextY
                    || p.part() >= MeshPayload.MAX_PARTS || !p.last() && p.part() == MeshPayload.MAX_PARTS - 1
                    || p.part() != nextPart || (nextPart == 0) != p.hasBiomes())
                throw new IllegalArgumentException("Discontinuous section");
            nextY = p.sectionY();
            area += p.faceArea();
            models += p.models().size();
            if (area > 3 * 17 * 256 || models > 4096) throw new IllegalArgumentException("Oversize section");
            parts.add(p);
            if (p.last()) {
                nextY++;
                complete++;
                nextPart = area = models = 0;
            } else nextPart++;
        }
        final int remaining = total - parts.size();
        final int open = count - complete;
        if (open > (long) maxY - nextY + 1 || remaining < open || remaining > open * MeshPayload.MAX_PARTS - nextPart)
            throw new IllegalArgumentException("Unreachable section count");
        if (complete > count || (complete == count) != (parts.size() == total)
                || parts.size() == total && nextPart != 0)
            throw new IllegalArgumentException("Inconsistent mesh manifest");
        return complete == count;
    }

    public record Section(int y, PackedBiomes field, List<MeshPayload.Quad> quads, List<MeshPayload.ModelBlock> models) {
        public int[] biomes() { return field.unpack(); }
    }

    public static List<Section> merge(final List<MeshPayload> ordered) {
        if (ordered.isEmpty()) return List.of();
        final MeshPayload origin = ordered.getFirst();
        long next = Integer.MIN_VALUE;
        int heads = 0;
        int area = 0, models = 0;
        for (final MeshPayload piece : ordered) {
            if (piece.part() == 0) area = models = 0;
            if (piece.quads().size() > MeshPayload.MAX_QUADS || piece.models().size() > 4096
                    || (area += piece.faceArea()) > 3 * 17 * 256 || (models += piece.models().size()) > 4096)
                throw new IllegalArgumentException("Oversize section");
            if (piece.part() != 0) continue;
            if (piece.chunkX() != origin.chunkX() || piece.chunkZ() != origin.chunkZ()
                    || piece.revision() != origin.revision() || piece.sectionY() < next
                    || ++heads > MeshPayload.MAX_SECTIONS) throw new IllegalArgumentException("Mixed section heads");
            next = (long) piece.sectionY() + 1;
        }
        return mergeValidated(ordered, heads);
    }

    private static List<Section> mergeValidated(final List<MeshPayload> ordered, final int heads) {
        final List<Section> result = new ArrayList<>(heads);
        for (int i = 0; i < ordered.size();) {
            final MeshPayload first = ordered.get(i++);
            if (first.part() != 0 || !first.hasBiomes()) throw new IllegalArgumentException("Missing section head");
            if (first.last()) {
                result.add(new Section(first.sectionY(), first.field(), first.quads(), first.models()));
                continue;
            }
            final int start = i - 1;
            int faces = first.quads().size(), blocks = first.models().size();
            MeshPayload last = first;
            while (!last.last()) {
                if (i == ordered.size()) throw new IllegalArgumentException("Missing final part");
                final MeshPayload p = ordered.get(i++);
                if (p.chunkX() != first.chunkX() || p.chunkZ() != first.chunkZ() || p.revision() != first.revision()
                        || p.hasBiomes() || p.part() >= MeshPayload.MAX_PARTS
                        || p.sectionY() != first.sectionY() || p.part() != last.part() + 1)
                    throw new IllegalArgumentException("Out of order");
                faces += p.quads().size();
                blocks += p.models().size();
                last = p;
            }
            final MeshPayload.Quad[] quads = faces == 0 ? null : new MeshPayload.Quad[faces];
            int offset = 0;
            final List<MeshPayload.ModelBlock> models = blocks == 0 ? List.of() : new ArrayList<>(blocks);
            for (int j = start; j < i; j++) {
                final MeshPayload piece = ordered.get(j);
                if (faces != 0) offset = piece.copyFaces(quads, offset);
                if (!piece.models().isEmpty()) {
                    models.addAll(piece.models());
                }
            }
            result.add(new Section(first.sectionY(), first.field(),
                    faces == 0 ? List.of() : Collections.unmodifiableList(Arrays.asList(quads)),
                    blocks == 0 ? models : Collections.unmodifiableList(models)));
        }
        return result;
    }

    public List<Section> finish() {
        if (complete != count || parts.size() != total) throw new IllegalStateException("Incomplete mesh");
        return mergeValidated(parts, count);
    }

    public long revision() { return revision; }
    public long started() { return started; }
}
