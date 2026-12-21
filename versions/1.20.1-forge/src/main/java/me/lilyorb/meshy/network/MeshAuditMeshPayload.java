package me.lilyorb.meshy.network;

import me.lilyorb.meshy.Meshy.Codec;

public record MeshAuditMeshPayload(long nonce, MeshPayload mesh) {
    public static final Codec<MeshAuditMeshPayload> CODEC = new Codec<>(
            (buffer, payload) -> {
                buffer.writeVarLong(payload.nonce());
                MeshPayload.CODEC.encode(buffer, payload.mesh());
            }, buffer -> {
                final long nonce = buffer.readVarLong();
                final MeshPayload mesh = MeshPayload.CODEC.decode(buffer);
                if (nonce < 0) throw new IllegalArgumentException("Invalid parity mesh nonce");
                return new MeshAuditMeshPayload(nonce, mesh);
            });
}
