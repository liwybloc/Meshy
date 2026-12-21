package me.lilyorb.meshy.network;

import me.lilyorb.meshy.Meshy.Codec;

public record MeshAuditResultPayload(long nonce, int checkedChunks, int checkedSections,
                                     int missingChunks, int staleChunks, int digestMismatches,
                                     int missingSections, int gpuMismatches, int unreadyChunks,
                                     String firstMismatch) {
    public MeshAuditResultPayload {
        if (nonce < 0 || checkedChunks != 1 || checkedSections < 0 || checkedSections > MeshPayload.MAX_SECTIONS
                || missingChunks < 0 || missingChunks > 1 || staleChunks < 0 || staleChunks > 1
                || digestMismatches < 0 || digestMismatches > 1 || missingSections < 0
                || missingSections > MeshPayload.MAX_SECTIONS - checkedSections || gpuMismatches < 0
                || gpuMismatches > checkedSections || unreadyChunks < 0 || unreadyChunks > 1
                || firstMismatch.length() > 256)
            throw new IllegalArgumentException("Invalid audit result");
    }

    public static final Codec<MeshAuditResultPayload> CODEC = new Codec<>(
            (buffer, payload) -> {
                buffer.writeVarLong(payload.nonce());
                buffer.writeVarInt(payload.checkedChunks());
                buffer.writeVarInt(payload.checkedSections());
                buffer.writeVarInt(payload.missingChunks());
                buffer.writeVarInt(payload.staleChunks());
                buffer.writeVarInt(payload.digestMismatches());
                buffer.writeVarInt(payload.missingSections());
                buffer.writeVarInt(payload.gpuMismatches());
                buffer.writeVarInt(payload.unreadyChunks());
                buffer.writeUtf(payload.firstMismatch(), 256);
            }, buffer -> new MeshAuditResultPayload(buffer.readVarLong(), buffer.readVarInt(),
                    buffer.readVarInt(), buffer.readVarInt(), buffer.readVarInt(), buffer.readVarInt(),
                    buffer.readVarInt(), buffer.readVarInt(), buffer.readVarInt(), buffer.readUtf(256)));

    public String status() {
        if (missingChunks != 0 || staleChunks != 0 || digestMismatches != 0 || missingSections != 0
                || unreadyChunks != 0 || checkedSections == 0) return "INCOMPLETE";
        return gpuMismatches > 0 ? "FAIL" : "MATCH";
    }
}
