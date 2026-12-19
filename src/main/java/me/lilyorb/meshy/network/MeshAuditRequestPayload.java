package me.lilyorb.meshy.network;

import net.minecraft.network.RegistryFriendlyByteBuf;
import net.minecraft.network.codec.StreamCodec;
import net.minecraft.network.protocol.common.custom.CustomPacketPayload;
import net.minecraft.resources.Identifier;
import org.jspecify.annotations.NonNull;

public record MeshAuditRequestPayload(long nonce, int chunkX, int chunkZ, long revision,
                                      long contentHash, int sectionCount, int partCount, long scene)
        implements CustomPacketPayload {
    public MeshAuditRequestPayload(final long nonce, final int x, final int z, final long revision, final long hash, final int sections, final int parts) {
        this(nonce,x,z,revision,hash,sections,parts,0);
    }
    public static final Type<MeshAuditRequestPayload> TYPE =
            new Type<>(Identifier.fromNamespaceAndPath("meshy", "parity_request"));
    public static final StreamCodec<RegistryFriendlyByteBuf, MeshAuditRequestPayload> CODEC = StreamCodec.of(
            (buffer, payload) -> {
                validate(payload);
                buffer.writeVarLong(payload.nonce());
                buffer.writeVarInt(payload.chunkX());
                buffer.writeVarInt(payload.chunkZ());
                buffer.writeVarLong(payload.revision());
                buffer.writeLong(payload.contentHash());
                buffer.writeVarInt(payload.sectionCount());
                buffer.writeVarInt(payload.partCount());
                buffer.writeLong(payload.scene());
            }, buffer -> {
                final MeshAuditRequestPayload payload = new MeshAuditRequestPayload(buffer.readVarLong(),
                        buffer.readVarInt(), buffer.readVarInt(), buffer.readVarLong(), buffer.readLong(),
                        buffer.readVarInt(), buffer.readVarInt(), buffer.readLong());
                validate(payload);
                return payload;
            });

    private static void validate(final MeshAuditRequestPayload payload) {
        if (payload.nonce() < 0 || payload.revision() < 0 || payload.sectionCount() < 1
                || payload.sectionCount() > MeshPayload.MAX_SECTIONS || payload.partCount() < payload.sectionCount()
                || payload.partCount() > payload.sectionCount() * MeshPayload.MAX_PARTS) {
            throw new IllegalArgumentException("Invalid parity request");
        }
    }

    @Override public @NonNull Type<MeshAuditRequestPayload> type() { return TYPE; }
}
