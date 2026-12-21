package me.lilyorb.meshy.network;

import me.lilyorb.meshy.Meshy.Codec;

public record MeshReadyPayload(int chunkX, int chunkZ, long revision, long ticket) {
    public static final Codec<MeshReadyPayload> CODEC = new Codec<>(
            (buffer, payload) -> {
                buffer.writeVarInt(payload.chunkX());
                buffer.writeVarInt(payload.chunkZ());
                buffer.writeVarLong(payload.revision());
                buffer.writeVarLong(payload.ticket());
            }, buffer -> new MeshReadyPayload(buffer.readVarInt(), buffer.readVarInt(), buffer.readVarLong(), buffer.readVarLong()));

    public MeshReadyPayload {
        if (ticket <= 0 || revision < 0) throw new IllegalArgumentException("Invalid mesh receipt");
    }
}
