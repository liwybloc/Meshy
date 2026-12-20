package me.lilyorb.meshy.network;

import net.minecraft.network.RegistryFriendlyByteBuf;
import net.minecraft.network.codec.StreamCodec;
import net.minecraft.network.protocol.common.custom.CustomPacketPayload;
import net.minecraft.resources.Identifier;
import org.jspecify.annotations.NonNull;

public record MeshAuditMeshPayload(long nonce, MeshPayload mesh) implements CustomPacketPayload {
    public static final Type<MeshAuditMeshPayload> TYPE =
            new Type<>(Identifier.fromNamespaceAndPath("meshy", "parity_mesh_v20"));
    public static final StreamCodec<RegistryFriendlyByteBuf, MeshAuditMeshPayload> CODEC = StreamCodec.of(
            (buffer, payload) -> {
                buffer.writeVarLong(payload.nonce());
                MeshPayload.CODEC.encode(buffer, payload.mesh());
            }, buffer -> {
                final long nonce = buffer.readVarLong();
                final MeshPayload mesh = MeshPayload.CODEC.decode(buffer);
                if (nonce < 0) throw new IllegalArgumentException("Invalid parity mesh nonce");
                return new MeshAuditMeshPayload(nonce, mesh);
            });

    @Override public @NonNull Type<MeshAuditMeshPayload> type() { return TYPE; }
}
