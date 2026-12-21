package me.lilyorb.meshy.network;

import net.minecraft.network.RegistryFriendlyByteBuf;
import net.minecraft.network.codec.StreamCodec;
import net.minecraft.network.protocol.common.custom.CustomPacketPayload;
import net.minecraft.resources.Identifier;
import org.jspecify.annotations.NonNull;

public record CompressedMeshPayload(
        long generation,
        long sequence,
        int uncompressedLength,
        byte[] data
) implements CustomPacketPayload {

    public static final Type<CompressedMeshPayload> TYPE =
            new Type<>(Identifier.fromNamespaceAndPath("meshy", "compressed_batch"));

    public static final int MAX_UNCOMPRESSED = 256 * 1024 + 5;
    public static final int MAX_COMPRESSED = MAX_UNCOMPRESSED + 1024;

    public static final StreamCodec<RegistryFriendlyByteBuf, CompressedMeshPayload> CODEC = StreamCodec.of(CompressedMeshPayload::write, CompressedMeshPayload::read);

    public CompressedMeshPayload {
        if (generation < 0 || sequence < 0) {
            throw new IllegalArgumentException("Invalid compression sequence");
        }

        if (uncompressedLength < 1 || uncompressedLength > MAX_UNCOMPRESSED) {
            throw new IllegalArgumentException("Invalid uncompressed length");
        }

        if (data == null || data.length < 1 || data.length > MAX_COMPRESSED) {
            throw new IllegalArgumentException("Invalid compressed data");
        }

        data = data.clone();
    }

    public int compressedLength() { return data.length; }

    public java.nio.ByteBuffer input() { return java.nio.ByteBuffer.wrap(data).asReadOnlyBuffer(); }

    @Override
    public byte[] data() {
        return data.clone();
    }

    private static void write(
            final RegistryFriendlyByteBuf buffer,
            final CompressedMeshPayload payload
    ) {
        buffer.writeVarLong(payload.generation());
        buffer.writeVarLong(payload.sequence());
        buffer.writeVarInt(payload.uncompressedLength());
        buffer.writeVarInt(payload.data.length);
        buffer.writeBytes(payload.data);
    }

    private static CompressedMeshPayload read(final RegistryFriendlyByteBuf buffer) {
        final long generation = buffer.readVarLong();
        final long sequence = buffer.readVarLong();
        final int length = buffer.readVarInt();
        final int compressedLength = buffer.readVarInt();

        if (length < 1 || length > MAX_UNCOMPRESSED
                || compressedLength < 1 || compressedLength > MAX_COMPRESSED
                || compressedLength > buffer.readableBytes()) {
            throw new IllegalArgumentException("Invalid compressed mesh length");
        }

        final byte[] data = new byte[compressedLength];
        buffer.readBytes(data);

        return new CompressedMeshPayload(generation, sequence, length, data);
    }

    @Override
    public @NonNull Type<CompressedMeshPayload> type() {
        return TYPE;
    }
}