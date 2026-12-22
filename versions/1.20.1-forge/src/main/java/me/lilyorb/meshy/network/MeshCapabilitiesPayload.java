package me.lilyorb.meshy.network;

import me.lilyorb.meshy.Meshy.Codec;

public record MeshCapabilitiesPayload(int protocol, boolean rendererAvailable) {
    public static final int PROTOCOL = 28;
    public static final Codec<MeshCapabilitiesPayload> CODEC =
            new Codec<>((buffer, payload) -> {
                buffer.writeVarInt(payload.protocol);
                buffer.writeBoolean(payload.rendererAvailable);
            }, buffer -> {
                final int protocol = buffer.readVarInt();
                final int flag = buffer.readUnsignedByte();
                if (flag > 1) throw new IllegalArgumentException("Invalid renderer flag");
                return new MeshCapabilitiesPayload(protocol, flag != 0);
            });
}
