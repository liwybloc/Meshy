package me.lilyorb.meshy.util.network;

import me.lilyorb.meshy.network.MeshPayload;

import java.util.List;

public final class MeshDigest {
    private MeshDigest() { }

    public static long contentHash(final int sectionCount, final List<MeshPayload> payloads) {
        long value = 0xcbf29ce484222325L ^ sectionCount;
        for (final MeshPayload payload : payloads) {
            value = (value ^ payload.sectionY()) * 0x100000001b3L;
            value = (value ^ payload.part()) * 0x100000001b3L;
            value = (value ^ (payload.last() ? 1 : 0)) * 0x100000001b3L;
            value = (value ^ payload.biomeHash()) * 0x100000001b3L;
            value = (value ^ payload.quads().hashCode()) * 0x100000001b3L;
            value = (value ^ payload.models().hashCode()) * 0x100000001b3L;
        }
        return value;
    }
}
