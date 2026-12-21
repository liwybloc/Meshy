package me.lilyorb.meshy.network;

import me.lilyorb.meshy.Meshy.Codec;

public record MeshControlPayload(int chunkX, int chunkZ, long revision, boolean unload,
                                 int sectionCount) {
    public static final Codec<MeshControlPayload> CODEC =
            new Codec<>((buffer, payload) -> {
                buffer.writeVarInt(payload.chunkX);
                buffer.writeVarInt(payload.chunkZ);
                buffer.writeVarLong(payload.revision);
                buffer.writeBoolean(payload.unload);
                buffer.writeVarInt(payload.sectionCount);
            }, buffer -> {
                final int x = buffer.readVarInt();
                final int z = buffer.readVarInt();
                final long revision = buffer.readVarLong();
                final int flag = buffer.readUnsignedByte();
                if (flag > 1) throw new IllegalArgumentException("Invalid unload flag");
                final boolean unload = flag != 0;
                final int count = buffer.readVarInt();
                if (revision < 0 || count < 0 || count > MeshPayload.MAX_SECTIONS || unload && count != 0) {
                    throw new IllegalArgumentException("Invalid mesh control");
                }
                return new MeshControlPayload(x, z, revision, unload, count);
            });
}
