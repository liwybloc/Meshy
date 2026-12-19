package me.lilyorb.meshy.network;

import net.minecraft.network.RegistryFriendlyByteBuf;
import net.minecraft.network.codec.StreamCodec;
import net.minecraft.network.protocol.common.custom.CustomPacketPayload;
import net.minecraft.resources.Identifier;
import org.jspecify.annotations.NonNull;

public record MeshReadyPayload(int chunkX, int chunkZ, long revision, long ticket) implements CustomPacketPayload {
    public static final Type<MeshReadyPayload> TYPE =
            new Type<>(Identifier.fromNamespaceAndPath("meshy", "mesh_ready"));
    public static final StreamCodec<RegistryFriendlyByteBuf, MeshReadyPayload> CODEC = StreamCodec.of(
            (buffer, payload) -> {
                buffer.writeVarInt(payload.chunkX());
                buffer.writeVarInt(payload.chunkZ());
                buffer.writeVarLong(payload.revision());
                buffer.writeVarLong(payload.ticket());
            }, buffer -> new MeshReadyPayload(buffer.readVarInt(), buffer.readVarInt(), buffer.readVarLong(), buffer.readVarLong()));

    public MeshReadyPayload {
        if (ticket <= 0 || revision < 0) throw new IllegalArgumentException("Invalid mesh receipt");
    }

    @Override
    public @NonNull Type<MeshReadyPayload> type() { return TYPE; }
}
