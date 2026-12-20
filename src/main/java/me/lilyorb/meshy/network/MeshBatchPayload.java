package me.lilyorb.meshy.network;

import me.lilyorb.meshy.mesh.PackedBiomes;
import me.lilyorb.meshy.server.MeshGeneration;
import java.util.ArrayList;
import java.util.List;
import net.minecraft.network.RegistryFriendlyByteBuf;
import net.minecraft.network.codec.StreamCodec;
import net.minecraft.network.protocol.common.custom.CustomPacketPayload;
import net.minecraft.resources.Identifier;
import org.jspecify.annotations.NonNull;

public record MeshBatchPayload(long base, int sections, int offset, int total, long ticket,
                               List<MeshPayload> pieces) implements CustomPacketPayload {
    public static final Type<MeshBatchPayload> TYPE = new Type<>(Identifier.fromNamespaceAndPath("meshy", "batch"));
    public static final StreamCodec<RegistryFriendlyByteBuf, MeshBatchPayload> CODEC =
            StreamCodec.of((b,p) -> p.write(b), MeshBatchPayload::read);
    public static final int LIMIT = 256 * 1024;

    public MeshBatchPayload(final long base, final int sections, final int offset, final int total, final boolean ack, final List<MeshPayload> pieces) {
        this(base, sections, offset, total, ack ? 1 : 0, pieces);
    }
    public boolean needsAck() { return ticket != 0; }

    public MeshBatchPayload {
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

    private static void check(final long base, final int sections, final int offset, final int total, final int count) {
        if (base < -1 || sections < 1 || sections > MeshPayload.MAX_SECTIONS || total < sections
                || total > sections * MeshPayload.MAX_PARTS || count < 1 || count > total
                || offset < 0 || offset > total - count) throw new IllegalArgumentException("Invalid mesh batch");
    }


    private static int bound(final MeshPayload p) {
        if (p.quads().size() > MeshPayload.MAX_QUADS || p.models().size() > 4096)
            throw new IllegalArgumentException("Oversize part");
        final int biomes = p.mixedBiomes() ? 18432 : 0;
        return 64 + biomes + 20 * p.quads().size() + 25 * p.models().size();
    }

    public static List<MeshBatchPayload> split(final long base, final int sections, final boolean ack, final List<MeshPayload> parts) {
        return split(base, sections, ack ? 1L : 0L, parts);
    }
    public static List<MeshBatchPayload> split(final long base, final int sections, final long ticket, final List<MeshPayload> parts) {
        check(base, sections, 0, parts.size(), parts.size());
        final MeshPayload first = parts.getFirst();
        final List<MeshBatchPayload> result = new ArrayList<>();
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
            result.add(new MeshBatchPayload(base, sections, start, parts.size(), ticket, parts.subList(start, end)));
            start = end;
        }
        if (result.isEmpty()) throw new IllegalArgumentException("Missing mesh");
        return List.copyOf(result);
    }

    private void write(final RegistryFriendlyByteBuf b) {
        b.writeVarLong(base + 1);
        b.writeVarInt(sections);
        b.writeVarInt(offset);
        b.writeVarInt(total);
        b.writeVarLong(ticket);
        b.writeVarInt(pieces.size());
        final MeshPayload first = pieces.getFirst();
        b.writeVarInt(first.chunkX());
        b.writeVarInt(first.chunkZ());
        b.writeVarLong(first.revision());
        int expectedY = 0;
        MeshPayload previous = null;
        for (int i = 0; i < pieces.size(); i++) {
            final MeshPayload piece = pieces.get(i);
            piece.checkHeader();
            final int deltaY = piece.sectionY() - expectedY;
            b.writeVarInt(deltaY << 1 ^ deltaY >> 31);
            expectedY = piece.sectionY() + (piece.last() ? 1 : 0);
            final boolean inherit = piece.part() == 0 && previous != null && previous.sameBiomes(piece);
            final boolean empty = inherit && piece.last() && piece.quads().isEmpty() && piece.models().isEmpty();
            final int span = surfaceSpan(i);
            if (span > 0) {
                b.writeByte(32 | (inherit ? 8 : 0));
                b.writeVarInt((span-1) * MeshPayload.MAX_QUADS + pieces.get(i+span-1).quads().size());
                final MeshPayload attributes = new MeshPayload(piece.chunkX(), piece.chunkZ(), piece.sectionY(),
                        piece.revision(), 0, true, null, List.of(), piece.models(), piece.field());
                attributes.writeBody(b, inherit);
                piece.seed().write(b);
                piece.seed().writeLight(b);
                previous = piece;
                expectedY = piece.sectionY() + 1;
                i += span - 1;
                continue;
            }
            b.writeByte(piece.part() | (piece.last() ? 4 : 0) | (inherit ? 8 : 0) | (empty ? 16 : 0));
            if (!empty) piece.writeBody(b, inherit);
            if (piece.part() == 0) previous = piece;
        }
    }

    public int surfaceSections() {
        int count = 0;
        for (int i = 0; i < pieces.size(); i++) if (surfaceSpan(i) > 0) count++;
        return count;
    }

    private int surfaceSpan(final int index) {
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

    private static MeshBatchPayload read(final RegistryFriendlyByteBuf b) {
        final int before = b.readerIndex();
        final long encodedBase = b.readVarLong();
        if (encodedBase < 0) throw new IllegalArgumentException("Invalid batch base");
        final long base = encodedBase - 1;
        final int sections = b.readVarInt();
        int offset = b.readVarInt();
        final int total = b.readVarInt();
        final long ticket = b.readVarLong();
        final int count = b.readVarInt();
        if (ticket < 0 || base != -1 && ticket != 0) throw new IllegalArgumentException("Invalid ticket");
        check(base, sections, offset, total, count);
        final int x = b.readVarInt(), z = b.readVarInt();
        final long revision = b.readVarLong();
        if (revision < 0 || revision <= base) throw new IllegalArgumentException("Invalid batch revision");
        final List<MeshPayload> pieces = new ArrayList<>(count);
        int budget = LIMIT - 32;
        int expectedY = 0;
        PackedBiomes previous = null;
        for (int i = 0; i < count; i++) {
            final int encoded = b.readVarInt();
            final int y = expectedY + ((encoded >>> 1) ^ -(encoded & 1));
            final int flags = b.readUnsignedByte();
            final int part = flags & 3;
            final boolean last = (flags & 4) != 0;
            expectedY = y + (last ? 1 : 0);
            final boolean inherit = (flags & 8) != 0;
            if (flags == 32 || flags == 40) {
                if (!b.isReadable() || inherit && previous == null)
                    throw new IllegalArgumentException("Missing surface header");
                final int faces = b.readVarInt();
                final int span = (faces + MeshPayload.MAX_QUADS - 1) / MeshPayload.MAX_QUADS;
                if (faces < SurfaceSeed.MIN_FACES || faces > 3 * 17 * 256 || span > count-i || budget < faces * 20)
                    throw new IllegalArgumentException("Invalid surface span");
                final var attributes = MeshPayload.readBody(b,x,z,y,revision,0,true,inherit ? previous : null);
                if (!attributes.quads().isEmpty()) throw new IllegalArgumentException("Duplicate geometry");
                previous = attributes.packed();
                final var snapshot = SurfaceSeed.read(b, previous.unpack());
                final var restored = MeshGeneration.restoreFaces(snapshot, faces);
                for (int k = 0; k < span; k++) {
                    final int from = k * MeshPayload.MAX_QUADS;
                    final var output = new MeshPayload(x,z,y,revision,k,k+1 == span,null,
                            restored.subList(from, Math.min(from + MeshPayload.MAX_QUADS,faces)),
                            k == 0 ? attributes.models() : List.of(),k == 0 ? previous : null);
                    budget -= bound(output);
                    pieces.add(output);
                }
                if (budget < 0 || b.readerIndex() - before > LIMIT) throw new IllegalArgumentException("Oversize surface");
                expectedY = y+1;
                i += span-1;
                continue;
            }
            if (flags > 15 && flags != 28 || inherit && (previous == null || part != 0) || !last && part == MeshPayload.MAX_PARTS - 1)
                throw new IllegalArgumentException("Invalid batch flags");
            if (flags == 28) pieces.add(new MeshPayload(x, z, y, revision, 0, true, null, List.of(), List.of(), previous));
            else pieces.add(MeshPayload.readBody(b, x, z, y, revision, part, last, inherit ? previous : null));
            if (part == 0) previous = pieces.getLast().packed();
            budget -= bound(pieces.getLast());
            if (budget < 0 || b.readerIndex() - before > LIMIT) throw new IllegalArgumentException("Oversize batch");
        }
        return new MeshBatchPayload(base, sections, offset, total, ticket, pieces);
    }

    @Override public @NonNull Type<MeshBatchPayload> type() { return TYPE; }
}
