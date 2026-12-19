package me.lilyorb.meshy.network;

import net.minecraft.network.RegistryFriendlyByteBuf;
import net.minecraft.network.codec.StreamCodec;
import net.minecraft.network.protocol.common.custom.CustomPacketPayload;
import net.minecraft.resources.Identifier;
import org.jspecify.annotations.NonNull;

public record MeshCapabilitiesPayload(int protocol, boolean rendererAvailable) implements CustomPacketPayload {
    public static final int PROTOCOL = 11;
    public static final Type<MeshCapabilitiesPayload> TYPE =
            new Type<>(Identifier.fromNamespaceAndPath("meshy", "capabilities"));
    public static final StreamCodec<RegistryFriendlyByteBuf, MeshCapabilitiesPayload> CODEC =
            StreamCodec.of((buffer, payload) -> {
                buffer.writeVarInt(payload.protocol);
                buffer.writeBoolean(payload.rendererAvailable);
            }, buffer -> new MeshCapabilitiesPayload(buffer.readVarInt(), buffer.readBoolean()));

    @Override
    public @NonNull Type<MeshCapabilitiesPayload> type() {
        return TYPE;
    }
}
