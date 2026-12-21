package me.lilyorb.meshy.network;

import net.minecraft.network.FriendlyByteBuf;
import me.lilyorb.meshy.Meshy.Codec;

public final class CompressedMeshPayload {
    private final long generation;
    private final long sequence;
    private final int uncompressedLength;
    private final byte[] data;

    public long generation() { return generation; }
    public long sequence() { return sequence; }
    public int uncompressedLength() { return uncompressedLength; }

    public static final int MAX_UNCOMPRESSED = 256 * 1024 + 5;
    public static final int MAX_COMPRESSED = MAX_UNCOMPRESSED + 1024;

    public static final Codec<CompressedMeshPayload> CODEC = new Codec<>(CompressedMeshPayload::write, CompressedMeshPayload::read);

    public CompressedMeshPayload(final long generation, final long sequence, final int uncompressedLength,
                                 final byte[] data) {
        this(generation, sequence, uncompressedLength, data, false);
    }

    private CompressedMeshPayload(final long generation, final long sequence, final int uncompressedLength,
                                  final byte[] data, final boolean owned) {
        if (generation < 0 || sequence < 0) {
            throw new IllegalArgumentException("Invalid compression sequence");
        }

        if (uncompressedLength < 1 || uncompressedLength > MAX_UNCOMPRESSED) {
            throw new IllegalArgumentException("Invalid uncompressed length");
        }

        if (data == null || data.length < 1 || data.length > MAX_COMPRESSED) {
            throw new IllegalArgumentException("Invalid compressed data");
        }

        this.generation = generation;
        this.sequence = sequence;
        this.uncompressedLength = uncompressedLength;
        this.data = owned ? data : data.clone();
    }

    public int compressedLength() { return data.length; }

    public java.nio.ByteBuffer input() { return java.nio.ByteBuffer.wrap(data).asReadOnlyBuffer(); }

    public byte[] data() {
        return data.clone();
    }

    private static void write(
            final FriendlyByteBuf buffer,
            final CompressedMeshPayload payload
    ) {
        buffer.writeVarLong(payload.generation());
        buffer.writeVarLong(payload.sequence());
        buffer.writeVarInt(payload.uncompressedLength());
        buffer.writeVarInt(payload.data.length);
        buffer.writeBytes(payload.data);
    }

    private static CompressedMeshPayload read(final FriendlyByteBuf buffer) {
        final long generation = buffer.readVarLong();
        final long sequence = buffer.readVarLong();
        final int length = buffer.readVarInt();
        final int compressedLength = buffer.readVarInt();

        if (generation < 0 || sequence < 0 || length < 1 || length > MAX_UNCOMPRESSED
                || compressedLength < 1 || compressedLength > MAX_COMPRESSED
                || compressedLength > buffer.readableBytes()) {
            throw new IllegalArgumentException("Invalid compressed mesh length");
        }

        final byte[] data = new byte[compressedLength];
        buffer.readBytes(data);

        return new CompressedMeshPayload(generation, sequence, length, data, true);
    }
}
