package me.lilyorb.meshy.util.network;

import me.lilyorb.meshy.network.CompressedMeshPayload;
import me.lilyorb.meshy.mesh.PackedBiomes;
import me.lilyorb.meshy.network.MeshPayload;
import me.lilyorb.meshy.server.MeshGeneration;
import net.minecraft.network.RegistryFriendlyByteBuf;

import io.netty.buffer.Unpooled;
import net.minecraft.core.RegistryAccess;
import java.nio.ByteBuffer;
import java.util.ArrayList;
import java.util.List;

public final class MeshBatchCodec {
    private MeshBatchCodec() {}

    public static byte[] encode(final MeshBatch batch) {
        final var b = new RegistryFriendlyByteBuf(Unpooled.buffer(), RegistryAccess.EMPTY);
        try {
            write(b, batch);
            if (b.readableBytes() > MeshBatch.LIMIT) throw new IllegalArgumentException("Oversize batch");
            final byte[] bytes = new byte[b.readableBytes()];
            b.readBytes(bytes);
            return bytes;
        } finally {
            b.release();
        }
    }

    public static MeshBatch decode(final byte[] bytes) {
        if (bytes.length == 0 || bytes.length > MeshBatch.LIMIT) throw new IllegalArgumentException("Bad batch size");
        final var b = new RegistryFriendlyByteBuf(Unpooled.wrappedBuffer(bytes), RegistryAccess.EMPTY);
        try {
            final MeshBatch batch = read(b);
            if (b.isReadable()) throw new IllegalArgumentException("Trailing mesh bytes");
            return batch;
        } finally {
            b.release();
        }
    }

    public static ByteBuffer encode(final List<MeshBatch> batches) {
        if (batches.isEmpty() || batches.size() > 3) throw new IllegalArgumentException("Bad group count");
        if (batches.size() > 1) {
            for (final MeshBatch batch : batches) {
                if (batch.offset() != 0 || batch.total() != batch.pieces().size())
                    throw new IllegalArgumentException("Grouped fragment");
            }
        }
        return frame(batches.stream().map(MeshBatchCodec::encode).toList());
    }

    public static ByteBuffer frame(final List<byte[]> bodies) {
        if (bodies.isEmpty() || bodies.size() > 3) throw new IllegalArgumentException("Bad group count");
        int size = 1;
        for (final byte[] bytes : bodies) {
            if (bytes.length == 0 || bytes.length > MeshBatch.LIMIT) throw new IllegalArgumentException("Bad size");
            size += 4 + bytes.length;
        }
        if (size > CompressedMeshPayload.MAX_UNCOMPRESSED) throw new IllegalArgumentException("Oversize group");
        final ByteBuffer group = ByteBuffer.allocate(size).put((byte) bodies.size());
        for (final byte[] bytes : bodies) group.putInt(bytes.length).put(bytes);
        return group.flip();
    }

    public static List<MeshBatch> decode(final ByteBuffer input) {
        final ByteBuffer group = input.duplicate();
        if (!group.hasRemaining() || group.remaining() > CompressedMeshPayload.MAX_UNCOMPRESSED)
            throw new IllegalArgumentException("Bad group size");
        final int count = group.get();
        if (count < 1 || count > 3) throw new IllegalArgumentException("Bad group count");
        final int start = group.position();
        for (int i = 0; i < count; i++) {
            if (group.remaining() < 4) throw new IllegalArgumentException("Missing batch length");
            final int length = group.getInt();
            if (length < 1 || length > MeshBatch.LIMIT || length > group.remaining())
                throw new IllegalArgumentException("Invalid batch length");
            group.position(group.position() + length);
        }
        if (group.hasRemaining()) throw new IllegalArgumentException("Trailing group bytes");
        group.position(start);
        final List<MeshBatch> result = new ArrayList<>(count);
        for (int i = 0; i < count; i++) {
            final int length = group.getInt();
            final var view = group.slice(group.position(), length);
            group.position(group.position() + length);
            final var buffer = new RegistryFriendlyByteBuf(Unpooled.wrappedBuffer(view), RegistryAccess.EMPTY);
            final MeshBatch batch;
            try {
                batch = read(buffer);
                if (buffer.isReadable()) throw new IllegalArgumentException("Trailing mesh bytes");
            } finally {
                buffer.release();
            }
            if (count > 1 && (batch.offset() != 0 || batch.total() != batch.pieces().size()))
                throw new IllegalArgumentException("Grouped fragment");
            result.add(batch);
        }
        return List.copyOf(result);
    }

    public static void write(final RegistryFriendlyByteBuf b, final MeshBatch batch) {
        b.writeVarLong(batch.base() + 1);
        b.writeVarInt(batch.sections());
        b.writeVarInt(batch.offset());
        b.writeVarInt(batch.total());
        b.writeVarLong(batch.ticket());
        b.writeVarInt(batch.pieces().size());
        final MeshPayload first = batch.pieces().getFirst();
        b.writeVarInt(first.chunkX());
        b.writeVarInt(first.chunkZ());
        b.writeVarLong(first.revision());
        int expectedY = 0;
        MeshPayload previous = null;
        for (int i = 0; i < batch.pieces().size(); i++) {
            final MeshPayload piece = batch.pieces().get(i);
            piece.checkHeader();
            final int deltaY = piece.sectionY() - expectedY;
            b.writeVarInt(deltaY << 1 ^ deltaY >> 31);
            expectedY = piece.sectionY() + (piece.last() ? 1 : 0);
            final boolean inherit = piece.part() == 0 && previous != null && previous.sameBiomes(piece);
            final boolean empty = inherit && piece.last() && piece.quads().isEmpty() && piece.models().isEmpty();
            final int span = batch.surfaceSpan(i);
            if (span > 0) {
                final boolean predict = piece.seed().predicts(piece.models());
                b.writeByte(32 | (inherit ? 8 : 0) | (predict ? 64 : 0));
                b.writeVarInt((span-1) * MeshPayload.MAX_QUADS + batch.pieces().get(i+span-1).quads().size());
                final MeshPayload attributes = new MeshPayload(piece.chunkX(), piece.chunkZ(), piece.sectionY(),
                        piece.revision(), 0, true, null, List.of(), piece.models(), piece.field());
                if (predict) piece.seed().write(b);
                attributes.writeBody(b, inherit, predict ? piece.seed() : null);
                if (!predict) piece.seed().write(b);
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

    public static MeshBatch read(final RegistryFriendlyByteBuf b) {
        final int before = b.readerIndex();
        final long encodedBase = b.readVarLong();
        if (encodedBase < 0) throw new IllegalArgumentException("Invalid batch base");
        final long base = encodedBase - 1;
        final int sections = b.readVarInt();
        final int offset = b.readVarInt();
        final int total = b.readVarInt();
        final long ticket = b.readVarLong();
        final int count = b.readVarInt();
        if (ticket < 0 || base != -1 && ticket != 0) throw new IllegalArgumentException("Invalid ticket");
        MeshBatch.check(base, sections, offset, total, count);
        final int x = b.readVarInt(), z = b.readVarInt();
        final long revision = b.readVarLong();
        if (revision < 0 || revision <= base) throw new IllegalArgumentException("Invalid batch revision");
        final List<MeshPayload> pieces = new ArrayList<>(count);
        int budget = MeshBatch.LIMIT - 32;
        int expectedY = 0;
        PackedBiomes previous = null;
        SurfaceSeed.Decoder surfaces = null;
        for (int i = 0; i < count; i++) {
            final int encoded = b.readVarInt();
            final int y = expectedY + ((encoded >>> 1) ^ -(encoded & 1));
            final int flags = b.readUnsignedByte();
            final int part = flags & 3;
            final boolean last = (flags & 4) != 0;
            expectedY = y + (last ? 1 : 0);
            final boolean inherit = (flags & 8) != 0;
            if (flags == 32 || flags == 40 || flags == 96 || flags == 104) {
                if (!b.isReadable() || inherit && previous == null)
                    throw new IllegalArgumentException("Missing surface header");
                final int faces = b.readVarInt();
                final int span = (faces + MeshPayload.MAX_QUADS - 1) / MeshPayload.MAX_QUADS;
                if (faces < SurfaceSeed.MIN_FACES || faces > 3 * 17 * 256 || span > count-i || budget < faces * 20)
                    throw new IllegalArgumentException("Invalid surface span");
                if (surfaces == null) surfaces = new SurfaceSeed.Decoder();
                final int[] halo = (flags & 64) == 0 ? null : surfaces.readSolids(b);
                final var attributes = MeshPayload.readBody(b,x,z,y,revision,0,true,inherit ? previous : null,halo);
                if (!attributes.quads().isEmpty()) throw new IllegalArgumentException("Duplicate geometry");
                previous = attributes.packed();
                if (halo == null) surfaces.readSolids(b);
                final var snapshot = surfaces.section(b, previous);
                final var restored = MeshGeneration.restoreFaces(snapshot, faces);
                for (int k = 0; k < span; k++) {
                    final int from = k * MeshPayload.MAX_QUADS;
                    final var output = new MeshPayload(x,z,y,revision,k,k+1 == span,null,
                            restored.subList(from, Math.min(from + MeshPayload.MAX_QUADS,faces)),
                            k == 0 ? attributes.models() : List.of(),k == 0 ? previous : null);
                    budget -= MeshBatch.bound(output);
                    pieces.add(output);
                }
                if (budget < 0 || b.readerIndex() - before > MeshBatch.LIMIT) throw new IllegalArgumentException("Oversize surface");
                expectedY = y+1;
                i += span-1;
                continue;
            }
            if (flags > 15 && flags != 28 || inherit && (previous == null || part != 0) || !last && part == MeshPayload.MAX_PARTS - 1)
                throw new IllegalArgumentException("Invalid batch flags");
            if (flags == 28) pieces.add(new MeshPayload(x, z, y, revision, 0, true, null, List.of(), List.of(), previous));
            else pieces.add(MeshPayload.readBody(b, x, z, y, revision, part, last, inherit ? previous : null));
            if (part == 0) previous = pieces.getLast().packed();
            budget -= MeshBatch.bound(pieces.getLast());
            if (budget < 0 || b.readerIndex() - before > MeshBatch.LIMIT) throw new IllegalArgumentException("Oversize batch");
        }
        return new MeshBatch(base, sections, offset, total, ticket, pieces);
    }

}
