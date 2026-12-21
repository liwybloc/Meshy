
package me.lilyorb.meshy;

import java.util.concurrent.CompletableFuture;

import me.lilyorb.meshy.server.MeshGeneration.PreparedChunk;
import me.lilyorb.meshy.server.MeshParityCommand;
import me.lilyorb.meshy.server.diagnostics.BandwidthDebug;
import me.lilyorb.meshy.util.ChunkDelivery;
import me.lilyorb.meshy.util.ChunkTransitions;
import me.lilyorb.meshy.util.MeshJobs;
import me.lilyorb.meshy.util.PlayerStreams;
import me.lilyorb.meshy.network.LightPayload;
import me.lilyorb.meshy.network.MeshAuditMeshPayload;
import me.lilyorb.meshy.network.MeshAuditRequestPayload;
import me.lilyorb.meshy.network.MeshAuditResultPayload;
import me.lilyorb.meshy.network.MeshCapabilitiesPayload;
import me.lilyorb.meshy.network.MeshControlPayload;
import me.lilyorb.meshy.network.MeshReadyPayload;
import me.lilyorb.meshy.network.CompressedMeshPayload;

import net.fabricmc.api.ModInitializer;
import net.fabricmc.fabric.api.event.lifecycle.v1.ServerTickEvents;
import net.fabricmc.fabric.api.networking.v1.PayloadTypeRegistry;

import net.minecraft.server.level.ServerPlayer;
import net.minecraft.core.BlockPos;
import net.minecraft.core.SectionPos;
import net.minecraft.server.level.ServerLevel;
import net.minecraft.world.level.ChunkPos;
import net.minecraft.world.level.chunk.LevelChunk;

public final class Meshy implements ModInitializer {

    @Override
    public void onInitialize() {
        MeshyConfig.load();

        PayloadTypeRegistry.clientboundPlay().register(
                LightPayload.TYPE, LightPayload.CODEC
        );
        PayloadTypeRegistry.clientboundPlay().register(
                CompressedMeshPayload.TYPE, CompressedMeshPayload.CODEC
        );
        PayloadTypeRegistry.clientboundPlay().register(
                MeshAuditRequestPayload.TYPE, MeshAuditRequestPayload.CODEC
        );
        PayloadTypeRegistry.clientboundPlay().register(
                MeshAuditMeshPayload.TYPE, MeshAuditMeshPayload.CODEC
        );
        PayloadTypeRegistry.serverboundPlay().register(
                MeshAuditResultPayload.TYPE, MeshAuditResultPayload.CODEC
        );
        PayloadTypeRegistry.clientboundPlay().register(
                MeshControlPayload.TYPE, MeshControlPayload.CODEC
        );
        PayloadTypeRegistry.serverboundPlay().register(
                MeshCapabilitiesPayload.TYPE, MeshCapabilitiesPayload.CODEC
        );
        PayloadTypeRegistry.serverboundPlay().register(
                MeshReadyPayload.TYPE, MeshReadyPayload.CODEC
        );

        registerCommon();

        ServerTickEvents.END_SERVER_TICK.register(
                ChunkTransitions::tick
        );
    }

    private void registerCommon() {
        MeshParityCommand.register();
        BandwidthDebug.register();
        ChunkDelivery.register();
        MeshJobs.register();
        PlayerStreams.register();
    }

    public static boolean isMeshReady(
            final ServerPlayer player,
            final LevelChunk chunk
    ) {
        return ChunkDelivery.isMeshReady(player, chunk);
    }

    public static CompletableFuture<PreparedChunk> prepareAuditChunk(
            final ServerPlayer player,
            final LevelChunk chunk
    ) {
        return ChunkDelivery.prepareAuditChunk(player, chunk);
    }

    public static CompletableFuture<?> captureJob(
            final ServerLevel level,
            final ChunkPos pos,
            final long revision
    ) {
        return MeshJobs.captureJob(level, pos, revision);
    }

    public static long auditRevision(
            final ServerLevel level,
            final ChunkPos pos
    ) {
        return MeshJobs.auditRevision(level, pos);
    }

    public static boolean sendChunkData(
            final ServerPlayer player,
            final ServerLevel level,
            final LevelChunk chunk
    ) {
        return ChunkDelivery.sendChunkData(player, level, chunk);
    }

    public static void dropChunk(
            final ServerPlayer player,
            final ChunkPos pos
    ) {
        ChunkDelivery.dropChunk(player, pos);
    }

    public static void blockChanged(
            final ServerLevel level,
            final BlockPos pos
    ) {
        MeshJobs.blockChanged(level, pos);
    }

    public static void lightChanged(
            final ServerLevel level,
            final SectionPos section
    ) {
        MeshJobs.lightChanged(level, section);
    }

    public static void flushMeshes(final ServerPlayer player) {
        PlayerStreams.flushMeshes(player);
    }
}
